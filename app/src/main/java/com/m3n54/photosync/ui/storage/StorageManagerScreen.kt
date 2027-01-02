package com.m3n54.photosync.ui.storage

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.m3n54.photosync.R
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.domain.DuplicateCopyEntry
import com.m3n54.photosync.domain.DuplicateMediaGroup
import com.m3n54.photosync.domain.FolderSortMode
import com.m3n54.photosync.domain.FolderStorageBreakdown
import com.m3n54.photosync.domain.LargeMediaPreset
import com.m3n54.photosync.domain.LargeMediaSummary
import com.m3n54.photosync.domain.StorageAnalyzer
import com.m3n54.photosync.domain.StorageInsights
import com.m3n54.photosync.domain.StorageItemInsight
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.ui.gallery.AlbumPickerState
import com.m3n54.photosync.ui.gallery.BackupTargetPickerDialog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

private data class StorageFreeUpDialog(
    val items: List<LocalMediaItem>,
    val bytes: Long
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StorageManagerScreen(
    uiState: StorageManagerUiState,
    syncProgressFlow: StateFlow<SyncProgress> = MutableStateFlow(SyncProgress()),
    albumPickerStateFlow: StateFlow<AlbumPickerState> = MutableStateFlow(AlbumPickerState()),
    isSignedIn: Boolean,
    hasPermission: Boolean = true,
    isSyncRunning: Boolean = false,
    isFreeUpInProgress: Boolean,
    isRecoveringHistory: Boolean,
    onRequestPermission: () -> Unit = {},
    onOpenAppSettings: () -> Unit = {},
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onSelectTab: (StorageTab) -> Unit,
    onSetFolderSortMode: (FolderSortMode) -> Unit,
    onSetLargeMediaPreset: (LargeMediaPreset) -> Unit,
    onSetLargeVideosOnly: (Boolean) -> Unit,
    onStartDuplicateScan: () -> Unit,
    onCancelDuplicateScan: () -> Unit,
    onOpenFolderInGallery: (String) -> Unit,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onRefreshAlbums: () -> Unit,
    onStartBackup: (List<Long>, BackupAlbumTarget) -> Unit,
    onStopBackup: () -> Unit,
    onFreeUpSpace: (List<LocalMediaItem>) -> Unit,
    onOpenSettings: () -> Unit
) {
    var pendingBackupIds by remember { mutableStateOf<List<Long>?>(null) }
    var pendingFreeUpDialog by remember { mutableStateOf<StorageFreeUpDialog?>(null) }
    val actionsBusy = isSyncRunning || isFreeUpInProgress || isRecoveringHistory

    LaunchedEffect(isSignedIn) {
        if (!isSignedIn) {
            pendingBackupIds = null
        }
    }
    LaunchedEffect(hasPermission) {
        if (!hasPermission) {
            pendingBackupIds = null
            pendingFreeUpDialog = null
        }
    }

    fun requestBackup(ids: List<Long>) {
        if (ids.isEmpty()) return
        if (isSignedIn) {
            pendingBackupIds = ids
        } else {
            onOpenSettings()
        }
    }

    fun requestFreeUp(items: List<LocalMediaItem>, bytes: Long) {
        if (items.isEmpty()) return
        pendingFreeUpDialog = StorageFreeUpDialog(items = items, bytes = bytes)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.storage_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back)
                        )
                    }
                },
                actions = {
                    if (hasPermission) {
                        if (uiState.isRefreshing) {
                            CircularProgressIndicator(
                                modifier = Modifier.padding(end = 16.dp).size(20.dp),
                                strokeWidth = 2.dp
                            )
                        } else {
                            IconButton(onClick = onRefresh) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = stringResource(R.string.action_refresh)
                                )
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (!hasPermission) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(stringResource(R.string.permission_gallery_prompt))
                    Spacer(Modifier.size(12.dp))
                    Button(onClick = onRequestPermission) {
                        Text(stringResource(R.string.permission_grant_gallery))
                    }
                    Spacer(Modifier.size(8.dp))
                    OutlinedButton(onClick = onOpenAppSettings) {
                        Text(stringResource(R.string.permission_open_app_settings))
                    }
                }
                return@Scaffold
            }

            StorageSyncStatusBanner(
                syncProgressFlow = syncProgressFlow,
                isRecoveringHistory = isRecoveringHistory,
                onStopBackup = onStopBackup
            )

            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "tab_overview") {
                    FilterChip(
                        selected = uiState.selectedTab == StorageTab.OVERVIEW,
                        onClick = { onSelectTab(StorageTab.OVERVIEW) },
                        label = { Text(stringResource(R.string.storage_tab_overview)) }
                    )
                }
                item(key = "tab_large") {
                    FilterChip(
                        selected = uiState.selectedTab == StorageTab.LARGE_FILES,
                        onClick = { onSelectTab(StorageTab.LARGE_FILES) },
                        label = { Text(stringResource(R.string.storage_tab_large)) }
                    )
                }
                item(key = "tab_duplicates") {
                    FilterChip(
                        selected = uiState.selectedTab == StorageTab.DUPLICATES,
                        onClick = { onSelectTab(StorageTab.DUPLICATES) },
                        label = { Text(stringResource(R.string.storage_tab_duplicates)) }
                    )
                }
                item(key = "tab_failed") {
                    val failedCount = uiState.insights.failedItems.size
                    val label = if (failedCount > 0) {
                        stringResource(R.string.storage_tab_failed_count, failedCount)
                    } else {
                        stringResource(R.string.storage_tab_failed)
                    }
                    FilterChip(
                        selected = uiState.selectedTab == StorageTab.FAILED,
                        onClick = { onSelectTab(StorageTab.FAILED) },
                        label = { Text(label) }
                    )
                }
            }

            when (uiState.selectedTab) {
                StorageTab.OVERVIEW -> OverviewTabContent(
                    insights = uiState.insights,
                    sortMode = uiState.folderSortMode,
                    isSignedIn = isSignedIn,
                    actionsBusy = actionsBusy,
                    onSetSortMode = onSetFolderSortMode,
                    onOpenFolderInGallery = onOpenFolderInGallery,
                    onRequestBackup = ::requestBackup,
                    onRequestFreeUp = ::requestFreeUp
                )
                StorageTab.LARGE_FILES -> LargeFilesTabContent(
                    preset = uiState.largeMediaPreset,
                    videosOnly = uiState.largeVideosOnly,
                    summary = uiState.largeSummary,
                    isSignedIn = isSignedIn,
                    actionsBusy = actionsBusy,
                    onSetPreset = onSetLargeMediaPreset,
                    onSetVideosOnly = onSetLargeVideosOnly,
                    onOpenViewer = onOpenViewer,
                    onRequestBackup = ::requestBackup,
                    onRequestFreeUp = ::requestFreeUp
                )
                StorageTab.DUPLICATES -> DuplicatesTabContent(
                    candidateCount = uiState.sizeCollisionCandidateCount,
                    scanState = uiState.duplicateScanState,
                    isSignedIn = isSignedIn,
                    actionsBusy = actionsBusy,
                    onStartScan = onStartDuplicateScan,
                    onCancelScan = onCancelDuplicateScan,
                    onOpenViewer = onOpenViewer,
                    onRequestBackup = ::requestBackup,
                    onRequestFreeUp = ::requestFreeUp
                )
                StorageTab.FAILED -> FailedTabContent(
                    failedItems = uiState.insights.failedItems,
                    failedBytes = uiState.insights.failedBytes,
                    isSignedIn = isSignedIn,
                    actionsBusy = actionsBusy,
                    onOpenViewer = onOpenViewer,
                    onRequestBackup = ::requestBackup
                )
            }
        }
    }

    pendingBackupIds?.let { ids ->
        BackupTargetPickerDialog(
            itemCount = ids.size,
            albumPickerStateFlow = albumPickerStateFlow,
            onRefreshAlbums = onRefreshAlbums,
            onConfirm = { target ->
                pendingBackupIds = null
                onStartBackup(ids, target)
            },
            onDismiss = { pendingBackupIds = null }
        )
    }

    pendingFreeUpDialog?.let { dialog ->
        val mb = String.format(Locale.forLanguageTag("id-ID"), "%.1f", dialog.bytes / (1024.0 * 1024.0))
        AlertDialog(
            onDismissRequest = { pendingFreeUpDialog = null },
            title = { Text(stringResource(R.string.free_up_dialog_title)) },
            text = {
                Text(stringResource(R.string.free_up_dialog_message, dialog.items.size, mb))
            },
            confirmButton = {
                Button(
                    enabled = !actionsBusy,
                    onClick = {
                        val items = dialog.items
                        pendingFreeUpDialog = null
                        onFreeUpSpace(items)
                    }
                ) {
                    Text(stringResource(R.string.action_continue))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingFreeUpDialog = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun StorageSyncStatusBanner(
    syncProgressFlow: StateFlow<SyncProgress>,
    isRecoveringHistory: Boolean,
    onStopBackup: () -> Unit
) {
    val progress by syncProgressFlow.collectAsStateWithLifecycle()
    if (progress.isRunning) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val label = if (progress.currentFileName.isBlank()) {
                    stringResource(R.string.notif_preparing)
                } else {
                    stringResource(
                        R.string.sync_progress_uploading,
                        progress.currentIndex,
                        progress.totalCount,
                        progress.currentFileName
                    )
                }
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                if (progress.totalCount > 0) {
                    val processed = (progress.completedCount + progress.failedCount)
                        .coerceIn(0, progress.totalCount)
                    LinearProgressIndicator(
                        progress = { processed.toFloat() / progress.totalCount.toFloat() },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            OutlinedButton(onClick = onStopBackup) {
                Text(stringResource(R.string.action_stop_backup))
            }
        }
    } else if (isRecoveringHistory) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
            Text(
                text = stringResource(R.string.sync_recovering_history_banner),
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun OverviewTabContent(
    insights: StorageInsights,
    sortMode: FolderSortMode,
    isSignedIn: Boolean,
    actionsBusy: Boolean,
    onSetSortMode: (FolderSortMode) -> Unit,
    onOpenFolderInGallery: (String) -> Unit,
    onRequestBackup: (List<Long>) -> Unit,
    onRequestFreeUp: (List<LocalMediaItem>, Long) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "overview_hero") {
            StorageOverviewCard(
                insights = insights,
                isSignedIn = isSignedIn,
                actionsBusy = actionsBusy,
                onRequestBackup = onRequestBackup,
                onRequestFreeUp = onRequestFreeUp
            )
        }

        if (insights.folderBreakdowns.isNotEmpty()) {
            item(key = "folders_header") {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = stringResource(R.string.storage_folders_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 4.dp)
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item(key = "sort_total") {
                            FilterChip(
                                selected = sortMode == FolderSortMode.TOTAL_SIZE,
                                onClick = { onSetSortMode(FolderSortMode.TOTAL_SIZE) },
                                label = { Text(stringResource(R.string.storage_sort_total_size)) }
                            )
                        }
                        item(key = "sort_freeup") {
                            FilterChip(
                                selected = sortMode == FolderSortMode.FREE_UP_SIZE,
                                onClick = { onSetSortMode(FolderSortMode.FREE_UP_SIZE) },
                                label = { Text(stringResource(R.string.storage_sort_free_up)) }
                            )
                        }
                        item(key = "sort_pending") {
                            FilterChip(
                                selected = sortMode == FolderSortMode.PENDING_COUNT,
                                onClick = { onSetSortMode(FolderSortMode.PENDING_COUNT) },
                                label = { Text(stringResource(R.string.storage_sort_pending)) }
                            )
                        }
                    }
                }
            }

            items(insights.folderBreakdowns, key = { "folder_${it.bucketName}" }) { folder ->
                FolderBreakdownCard(
                    folder = folder,
                    isSignedIn = isSignedIn,
                    actionsBusy = actionsBusy,
                    onOpenGallery = { onOpenFolderInGallery(folder.bucketName) },
                    onBackupFolder = { onRequestBackup(folder.pendingBackupIds) },
                    onFreeUpFolder = { onRequestFreeUp(folder.freeUpItems, folder.freeUpBytes) }
                )
            }
        }
    }
}

@Composable
private fun StorageOverviewCard(
    insights: StorageInsights,
    isSignedIn: Boolean,
    actionsBusy: Boolean,
    onRequestBackup: (List<Long>) -> Unit,
    onRequestFreeUp: (List<LocalMediaItem>, Long) -> Unit
) {
    val freeUpColor = MaterialTheme.colorScheme.primary
    val unverifiedColor = MaterialTheme.colorScheme.secondary
    val pendingColor = MaterialTheme.colorScheme.tertiary
    val failedColor = MaterialTheme.colorScheme.error
    val trackColor = MaterialTheme.colorScheme.surfaceVariant

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.storage_overview_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )

            if (insights.totalCount == 0) {
                Text(
                    text = stringResource(R.string.storage_overview_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                return@Column
            }

            Text(
                text = stringResource(
                    R.string.storage_overview_total,
                    insights.totalCount,
                    StorageAnalyzer.formatBytes(insights.totalBytes)
                ),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )

            // Segmented proportional storage bar
            val total = insights.totalBytes.coerceAtLeast(1L).toFloat()
            val freeUpWeight = (insights.freeUpBytes / total).coerceIn(0f, 1f)
            val unverifiedWeight = (insights.syncedUnverifiedBytes / total).coerceIn(0f, 1f)
            val pendingWeight = ((insights.pendingOnlyBytes + insights.uploadingBytes) / total).coerceIn(0f, 1f)
            val failedWeight = (insights.failedBytes / total).coerceIn(0f, 1f)

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(12.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(trackColor)
            ) {
                if (freeUpWeight > 0f) {
                    Box(modifier = Modifier.weight(freeUpWeight).fillMaxHeight().background(freeUpColor))
                }
                if (unverifiedWeight > 0f) {
                    Box(modifier = Modifier.weight(unverifiedWeight).fillMaxHeight().background(unverifiedColor))
                }
                if (pendingWeight > 0f) {
                    Box(modifier = Modifier.weight(pendingWeight).fillMaxHeight().background(pendingColor))
                }
                if (failedWeight > 0f) {
                    Box(modifier = Modifier.weight(failedWeight).fillMaxHeight().background(failedColor))
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    LegendStatItem(
                        color = freeUpColor,
                        label = stringResource(R.string.storage_legend_free_up),
                        count = insights.freeUpItems.size,
                        bytes = insights.freeUpBytes,
                        modifier = Modifier.weight(1f)
                    )
                    LegendStatItem(
                        color = pendingColor,
                        label = stringResource(R.string.storage_legend_pending),
                        count = insights.pendingOnlyCount + insights.uploadingCount,
                        bytes = insights.pendingOnlyBytes + insights.uploadingBytes,
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    LegendStatItem(
                        color = unverifiedColor,
                        label = stringResource(R.string.storage_legend_synced_unverified),
                        count = insights.syncedUnverifiedCount,
                        bytes = insights.syncedUnverifiedBytes,
                        modifier = Modifier.weight(1f)
                    )
                    LegendStatItem(
                        color = failedColor,
                        label = stringResource(R.string.storage_legend_failed),
                        count = insights.failedItems.size,
                        bytes = insights.failedBytes,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = { onRequestBackup(insights.allPendingBackupIds) },
                    enabled = !actionsBusy && insights.allPendingBackupIds.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) {
                    val label = if (isSignedIn) {
                        stringResource(R.string.storage_action_backup_count, insights.allPendingBackupIds.size)
                    } else {
                        stringResource(R.string.action_login_first)
                    }
                    Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                OutlinedButton(
                    onClick = { onRequestFreeUp(insights.freeUpItems, insights.freeUpBytes) },
                    enabled = !actionsBusy && insights.freeUpItems.isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        stringResource(
                            R.string.storage_action_free_up_size,
                            StorageAnalyzer.formatBytes(insights.freeUpBytes)
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

@Composable
private fun LegendStatItem(
    color: Color,
    label: String,
    count: Int,
    bytes: Long,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .padding(top = 4.dp)
                .size(10.dp)
                .clip(CircleShape)
                .background(color)
        )
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = stringResource(
                    R.string.storage_legend_stat,
                    count,
                    StorageAnalyzer.formatBytes(bytes)
                ),
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium
            )
        }
    }
}

@Composable
private fun FolderBreakdownCard(
    folder: FolderStorageBreakdown,
    isSignedIn: Boolean,
    actionsBusy: Boolean,
    onOpenGallery: () -> Unit,
    onBackupFolder: () -> Unit,
    onFreeUpFolder: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = folder.bucketName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = stringResource(
                        R.string.storage_folder_summary,
                        folder.syncedCount,
                        folder.totalCount,
                        StorageAnalyzer.formatBytes(folder.totalBytes)
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            LinearProgressIndicator(
                progress = { folder.syncedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
            )

            if (folder.freeUpItems.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.storage_folder_free_up_hint,
                        folder.freeUpItems.size,
                        StorageAnalyzer.formatBytes(folder.freeUpBytes)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (folder.failedCount > 0) {
                Text(
                    text = stringResource(R.string.storage_folder_failed_hint, folder.failedCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(onClick = onOpenGallery) {
                    Text(stringResource(R.string.storage_folder_open_gallery))
                }
                Spacer(Modifier.weight(1f))
                if (folder.pendingBackupIds.isNotEmpty()) {
                    OutlinedButton(
                        onClick = onBackupFolder,
                        enabled = !actionsBusy
                    ) {
                        val label = if (isSignedIn) {
                            stringResource(R.string.storage_action_backup_count, folder.pendingBackupIds.size)
                        } else {
                            stringResource(R.string.action_login_first)
                        }
                        Text(label)
                    }
                }
                if (folder.freeUpItems.isNotEmpty()) {
                    Button(
                        onClick = onFreeUpFolder,
                        enabled = !actionsBusy
                    ) {
                        Text(stringResource(R.string.storage_item_free_up_short))
                    }
                }
            }
        }
    }
}

@Composable
private fun LargeFilesTabContent(
    preset: LargeMediaPreset,
    videosOnly: Boolean,
    summary: LargeMediaSummary,
    isSignedIn: Boolean,
    actionsBusy: Boolean,
    onSetPreset: (LargeMediaPreset) -> Unit,
    onSetVideosOnly: (Boolean) -> Unit,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onRequestBackup: (List<Long>) -> Unit,
    onRequestFreeUp: (List<LocalMediaItem>, Long) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(LargeMediaPreset.entries, key = { "preset_${it.name}" }) { option ->
                val mb = (option.minBytes / (1024L * 1024L)).toInt()
                FilterChip(
                    selected = preset == option,
                    onClick = { onSetPreset(option) },
                    label = { Text(stringResource(R.string.storage_large_preset_mb, mb)) }
                )
            }
            item(key = "videos_only") {
                FilterChip(
                    selected = videosOnly,
                    onClick = { onSetVideosOnly(!videosOnly) },
                    label = { Text(stringResource(R.string.storage_large_videos_only)) }
                )
            }
        }

        if (summary.items.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = stringResource(R.string.storage_large_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(
                        R.string.storage_large_summary,
                        summary.items.size,
                        StorageAnalyzer.formatBytes(summary.totalBytes)
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (summary.pendingBackupIds.isNotEmpty()) {
                        Button(
                            onClick = { onRequestBackup(summary.pendingBackupIds) },
                            enabled = !actionsBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            val label = if (isSignedIn) {
                                stringResource(R.string.storage_action_backup_count, summary.pendingBackupIds.size)
                            } else {
                                stringResource(R.string.action_login_first)
                            }
                            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (summary.freeUpItems.isNotEmpty()) {
                        OutlinedButton(
                            onClick = { onRequestFreeUp(summary.freeUpItems, summary.freeUpBytes) },
                            enabled = !actionsBusy,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                stringResource(
                                    R.string.storage_action_free_up_size,
                                    StorageAnalyzer.formatBytes(summary.freeUpBytes)
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(summary.items, key = { "large_${it.media.mediaStoreId}" }) { entry ->
                MediaInsightRow(
                    entry = entry,
                    actionsBusy = actionsBusy,
                    onClick = { onOpenViewer(entry.media) },
                    onBackup = { onRequestBackup(listOf(entry.media.mediaStoreId)) },
                    onFreeUp = { onRequestFreeUp(listOf(entry.media), entry.media.sizeBytes.coerceAtLeast(0L)) }
                )
            }
        }
    }
}

@Composable
private fun DuplicatesTabContent(
    candidateCount: Int,
    scanState: DuplicateScanUiState,
    isSignedIn: Boolean,
    actionsBusy: Boolean,
    onStartScan: () -> Unit,
    onCancelScan: () -> Unit,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onRequestBackup: (List<Long>) -> Unit,
    onRequestFreeUp: (List<LocalMediaItem>, Long) -> Unit
) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item(key = "dup_header") {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.storage_dup_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(R.string.storage_dup_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = if (candidateCount > 0) {
                            stringResource(R.string.storage_dup_candidates_hint, candidateCount)
                        } else {
                            stringResource(R.string.storage_dup_no_candidates)
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )

                    when (scanState) {
                        is DuplicateScanUiState.Scanning -> {
                            val total = scanState.totalCandidates.coerceAtLeast(1)
                            val pct = (scanState.scannedCount.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            Text(
                                text = stringResource(
                                    R.string.storage_dup_scanning,
                                    scanState.scannedCount,
                                    scanState.totalCandidates
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                            LinearProgressIndicator(
                                progress = { pct },
                                modifier = Modifier.fillMaxWidth()
                            )
                            OutlinedButton(onClick = onCancelScan) {
                                Text(stringResource(R.string.storage_dup_cancel_button))
                            }
                        }
                        else -> {
                            Button(
                                onClick = onStartScan,
                                enabled = candidateCount > 0
                            ) {
                                Text(
                                    if (scanState is DuplicateScanUiState.Completed) {
                                        stringResource(R.string.storage_dup_rescan_button)
                                    } else {
                                        stringResource(R.string.storage_dup_scan_button)
                                    }
                                )
                            }
                        }
                    }

                    if (scanState is DuplicateScanUiState.Error) {
                        Text(
                            text = stringResource(
                                R.string.storage_dup_error,
                                scanState.message ?: stringResource(R.string.storage_dup_error_fallback)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        if (scanState is DuplicateScanUiState.Completed) {
            val summary = scanState.summary
            item(key = "dup_summary") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (summary.groups.isEmpty()) {
                            Text(
                                text = stringResource(
                                    R.string.storage_dup_none_found,
                                    summary.totalCandidatesHashed
                                ),
                                style = MaterialTheme.typography.bodyMedium
                            )
                        } else {
                            Text(
                                text = stringResource(
                                    R.string.storage_dup_summary,
                                    summary.groups.size,
                                    summary.totalRedundantCount,
                                    StorageAnalyzer.formatBytes(summary.totalReclaimableBytes)
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (summary.freeUpEligibleRedundantItems.isNotEmpty()) {
                                    Button(
                                        onClick = {
                                            onRequestFreeUp(
                                                summary.freeUpEligibleRedundantItems,
                                                summary.freeUpEligibleRedundantBytes
                                            )
                                        },
                                        enabled = !actionsBusy,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Text(
                                            stringResource(
                                                R.string.storage_dup_action_free_up,
                                                StorageAnalyzer.formatBytes(summary.freeUpEligibleRedundantBytes)
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                if (summary.primaryIdsNeedingBackup.isNotEmpty()) {
                                    OutlinedButton(
                                        onClick = { onRequestBackup(summary.primaryIdsNeedingBackup) },
                                        enabled = !actionsBusy,
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        val label = if (isSignedIn) {
                                            stringResource(
                                                R.string.storage_dup_action_backup_one,
                                                summary.primaryIdsNeedingBackup.size
                                            )
                                        } else {
                                            stringResource(R.string.action_login_first)
                                        }
                                        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                        if (summary.unreadableSkippedCount > 0) {
                            Text(
                                text = stringResource(
                                    R.string.storage_dup_unreadable_note,
                                    summary.unreadableSkippedCount
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (scanState.hasNewerMediaSinceScan) {
                            Text(
                                text = stringResource(R.string.storage_dup_stale_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                }
            }

            items(
                summary.groups,
                key = { "dup_group_${it.contentSha256}_${it.sizeBytes}_${it.isVideo}" }
            ) { group ->
                DuplicateGroupCard(
                    group = group,
                    actionsBusy = actionsBusy,
                    onOpenViewer = onOpenViewer,
                    onBackupPrimary = { id -> onRequestBackup(listOf(id)) },
                    onFreeUpRedundant = { items, bytes -> onRequestFreeUp(items, bytes) }
                )
            }
        }
    }
}

@Composable
private fun DuplicateGroupCard(
    group: DuplicateMediaGroup,
    actionsBusy: Boolean,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onBackupPrimary: (Long) -> Unit,
    onFreeUpRedundant: (List<LocalMediaItem>, Long) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = stringResource(
                    R.string.storage_dup_group_header,
                    group.copies.size,
                    StorageAnalyzer.formatBytes(group.sizeBytes),
                    StorageAnalyzer.formatBytes(group.reclaimableBytes)
                ),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold
            )

            group.copies.forEachIndexed { idx, copy ->
                if (idx > 0) HorizontalDivider()
                DuplicateCopyRow(copy = copy, onClick = { onOpenViewer(copy.media) })
            }

            if (group.freeUpEligibleRedundantItems.isNotEmpty() || group.needsBackupPrimaryId != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    group.needsBackupPrimaryId?.let { primaryId ->
                        OutlinedButton(
                            onClick = { onBackupPrimary(primaryId) },
                            enabled = !actionsBusy
                        ) {
                            Text(stringResource(R.string.storage_item_backup_short))
                        }
                    }
                    if (group.freeUpEligibleRedundantItems.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                onFreeUpRedundant(
                                    group.freeUpEligibleRedundantItems,
                                    group.sizeBytes * group.freeUpEligibleRedundantItems.size
                                )
                            },
                            enabled = !actionsBusy
                        ) {
                            Text(stringResource(R.string.storage_item_free_up_short))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DuplicateCopyRow(
    copy: DuplicateCopyEntry,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        MediaSmallThumbnail(item = copy.media)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = copy.media.displayName,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = copy.media.bucketName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusPill(
                text = if (copy.isPrimaryKeep) {
                    stringResource(R.string.storage_dup_badge_primary)
                } else {
                    stringResource(R.string.storage_dup_badge_redundant)
                },
                containerColor = if (copy.isPrimaryKeep) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.secondaryContainer
                },
                contentColor = if (copy.isPrimaryKeep) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSecondaryContainer
                }
            )
            SyncStatusLabel(status = copy.status)
        }
    }
}

@Composable
private fun FailedTabContent(
    failedItems: List<StorageItemInsight>,
    failedBytes: Long,
    isSignedIn: Boolean,
    actionsBusy: Boolean,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onRequestBackup: (List<Long>) -> Unit
) {
    if (failedItems.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = stringResource(R.string.storage_failed_empty_title),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.storage_failed_empty_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(
                        R.string.storage_failed_summary,
                        failedItems.size,
                        StorageAnalyzer.formatBytes(failedBytes)
                    ),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { onRequestBackup(failedItems.map { it.media.mediaStoreId }) },
                    enabled = !actionsBusy
                ) {
                    val label = if (isSignedIn) {
                        stringResource(R.string.storage_failed_retry_all, failedItems.size)
                    } else {
                        stringResource(R.string.action_login_first)
                    }
                    Text(label)
                }
            }
        }

        LazyColumn(
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(failedItems, key = { "failed_${it.media.mediaStoreId}" }) { entry ->
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenViewer(entry.media) },
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            MediaSmallThumbnail(item = entry.media)
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = entry.media.displayName,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = stringResource(
                                        R.string.storage_item_subtitle,
                                        entry.media.bucketName,
                                        StorageAnalyzer.formatBytes(entry.media.sizeBytes)
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(
                                onClick = { onRequestBackup(listOf(entry.media.mediaStoreId)) },
                                enabled = !actionsBusy
                            ) {
                                Text(stringResource(R.string.storage_failed_retry_one))
                            }
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = entry.errorMessage?.takeIf { it.isNotBlank() }
                                    ?: stringResource(R.string.storage_failed_unknown_error),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MediaInsightRow(
    entry: StorageItemInsight,
    actionsBusy: Boolean,
    onClick: () -> Unit,
    onBackup: () -> Unit,
    onFreeUp: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MediaSmallThumbnail(item = entry.media)
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = entry.media.displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = stringResource(
                        R.string.storage_item_subtitle,
                        entry.media.bucketName,
                        StorageAnalyzer.formatBytes(entry.media.sizeBytes)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (entry.media.isVideo) {
                        StatusPill(
                            text = stringResource(R.string.storage_item_video_badge),
                            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                            contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                    SyncStatusLabel(status = entry.status)
                }
            }

            if (entry.canDeleteLocal) {
                OutlinedButton(onClick = onFreeUp, enabled = !actionsBusy) {
                    Text(stringResource(R.string.storage_item_free_up_short))
                }
            } else if (entry.status == SyncStatus.PENDING || entry.status == SyncStatus.FAILED) {
                Button(onClick = onBackup, enabled = !actionsBusy) {
                    Text(stringResource(R.string.storage_item_backup_short))
                }
            }
        }
    }
}

@Composable
private fun MediaSmallThumbnail(item: LocalMediaItem) {
    val context = LocalContext.current
    val shape = remember { RoundedCornerShape(8.dp) }
    val request = remember(item.mediaStoreId, item.dateModifiedSec, item.isVideo) {
        ImageRequest.Builder(context)
            .data(item.contentUri)
            .size(256, 256)
            .memoryCacheKey("storage_${item.mediaStoreId}_${item.dateModifiedSec}")
            .crossfade(false)
            .apply { if (item.isVideo) videoFrameMillis(0L) }
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = item.displayName,
        contentScale = ContentScale.Crop,
        modifier = Modifier
            .size(56.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant)
    )
}

@Composable
private fun StatusPill(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(color = containerColor, shape = RoundedCornerShape(6.dp)) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

@Composable
private fun SyncStatusLabel(status: SyncStatus) {
    val (labelRes, color) = when (status) {
        SyncStatus.SYNCED -> R.string.status_synced to MaterialTheme.colorScheme.primary
        SyncStatus.FAILED -> R.string.status_failed to MaterialTheme.colorScheme.error
        SyncStatus.UPLOADING -> R.string.status_uploading to MaterialTheme.colorScheme.tertiary
        SyncStatus.LOCAL_DELETED -> R.string.status_local_deleted to MaterialTheme.colorScheme.onSurfaceVariant
        SyncStatus.PENDING -> R.string.status_pending to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Text(
        text = stringResource(labelRes),
        style = MaterialTheme.typography.labelSmall,
        color = color
    )
}
