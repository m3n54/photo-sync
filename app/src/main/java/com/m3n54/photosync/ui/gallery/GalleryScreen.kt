package com.m3n54.photosync.ui.gallery

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.m3n54.photosync.R
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.domain.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.Locale

private data class FreeUpDialogState(
    val items: List<LocalMediaItem>,
    val bytes: Long,
    val fromSelection: Boolean,
    val skippedSelectedCount: Int
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GalleryScreen(
    uiState: GalleryUiState,
    syncProgressFlow: StateFlow<SyncProgress> = MutableStateFlow(SyncProgress()),
    albumPickerStateFlow: StateFlow<AlbumPickerState> = MutableStateFlow(AlbumPickerState()),
    isSignedIn: Boolean,
    hasPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenAppSettings: () -> Unit = {},
    onSelectBucket: (String?) -> Unit,
    onToggleSelect: (Long) -> Unit,
    onClearSelection: () -> Unit,
    onOpenViewer: (LocalMediaItem) -> Unit,
    onRefreshAlbums: () -> Unit = {},
    onStartBackup: (List<Long>, BackupAlbumTarget) -> Unit,
    onStopBackup: () -> Unit = {},
    onFreeUpSpace: (List<LocalMediaItem>) -> Unit,
    onDismissBackupSummary: () -> Unit = {},
    onSetGridColumns: (Int) -> Unit = {},
    onOpenStorageManager: () -> Unit = {},
    onOpenSettings: () -> Unit
) {
    var pendingFreeUpDialog by remember { mutableStateOf<FreeUpDialogState?>(null) }
    var pendingBackupIdsForDialog by remember { mutableStateOf<List<Long>?>(null) }
    var showGridMenu by remember { mutableStateOf(false) }
    val pinchPreviewScale = remember { Animatable(1f) }
    val gestureScope = rememberCoroutineScope()
    val gridState = rememberLazyGridState()
    var previousColumns by remember { mutableIntStateOf(uiState.gridColumns) }
    val tileMetrics = remember(uiState.gridColumns) {
        GridTileMetrics.forColumns(uiState.gridColumns)
    }
    val hasSelection = uiState.selectedIds.isNotEmpty()

    LaunchedEffect(hasSelection) {
        if (hasSelection) showGridMenu = false
    }

    LaunchedEffect(uiState.gridColumns) {
        if (uiState.gridColumns != previousColumns) {
            val anchorIndex = gridState.firstVisibleItemIndex
            previousColumns = uiState.gridColumns
            gridState.scrollToItem(anchorIndex)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                actions = {
                    if (hasSelection) {
                        TextButton(onClick = onClearSelection) {
                            Text(stringResource(R.string.action_cancel_count, uiState.selectedIds.size))
                        }
                    } else if (hasPermission) {
                        IconButton(onClick = onOpenStorageManager) {
                            Box {
                                Icon(
                                    painter = painterResource(R.drawable.ic_storage_insights),
                                    contentDescription = stringResource(R.string.action_storage_manager)
                                )
                                if (uiState.failedCount > 0) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(MaterialTheme.colorScheme.error)
                                    )
                                }
                            }
                        }
                        Box {
                            IconButton(onClick = { showGridMenu = true }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_grid_view),
                                    contentDescription = stringResource(R.string.action_grid_size)
                                )
                            }
                            DropdownMenu(
                                expanded = showGridMenu,
                                onDismissRequest = { showGridMenu = false }
                            ) {
                                (SyncSettings.MIN_GRID_COLUMNS..SyncSettings.MAX_GRID_COLUMNS).forEach { cols ->
                                    val isSelected = uiState.gridColumns == cols
                                    DropdownMenuItem(
                                        modifier = Modifier.semantics { selected = isSelected },
                                        text = { Text(stringResource(R.string.grid_columns_option, cols)) },
                                        trailingIcon = if (isSelected) {
                                            {
                                                Icon(
                                                    imageVector = Icons.Default.Check,
                                                    contentDescription = null
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            showGridMenu = false
                                            onSetGridColumns(cols)
                                        }
                                    )
                                }
                            }
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            Icons.Default.Settings,
                            contentDescription = stringResource(R.string.action_settings)
                        )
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

            if (uiState.hasPartialMediaAccess) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            stringResource(R.string.permission_partial_banner),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onRequestPermission) {
                            Text(stringResource(R.string.action_manage))
                        }
                    }
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "__all__") {
                    FilterChip(
                        selected = uiState.selectedBucket == null,
                        onClick = { onSelectBucket(null) },
                        label = { Text(stringResource(R.string.bucket_all)) }
                    )
                }
                items(uiState.buckets, key = { "bucket_$it" }) { bucket ->
                    FilterChip(
                        selected = uiState.selectedBucket == bucket,
                        onClick = { onSelectBucket(bucket) },
                        label = { Text(bucket) }
                    )
                }
            }

            val pendingIds = uiState.activePendingBackupIds
            val freeUpTargets = uiState.activeFreeUpTargets
            val freeUpBytes = uiState.activeFreeUpBytes

            // Isolated composable collects 250ms sync progress ticks without recomposing LazyVerticalGrid.
            GallerySyncHeaderAndActions(
                syncProgressFlow = syncProgressFlow,
                isSignedIn = isSignedIn,
                isFreeUpInProgress = uiState.isFreeUpInProgress,
                isRecoveringHistory = uiState.isRecoveringHistory,
                pendingIds = pendingIds,
                freeUpTargetsCount = freeUpTargets.size,
                onStartBackup = {
                    if (isSignedIn) {
                        if (pendingIds.isNotEmpty()) {
                            pendingBackupIdsForDialog = pendingIds
                        }
                    } else {
                        onOpenSettings()
                    }
                },
                onStopBackup = onStopBackup,
                onOpenFreeUpDialog = {
                    pendingFreeUpDialog = FreeUpDialogState(
                        items = freeUpTargets,
                        bytes = freeUpBytes,
                        fromSelection = hasSelection,
                        skippedSelectedCount = (uiState.selectedIds.size - freeUpTargets.size).coerceAtLeast(0)
                    )
                },
                onDismissBackupSummary = onDismissBackupSummary,
                onOpenSettings = onOpenSettings
            )

            val gridItems = remember(uiState.gridItems, uiState.groupedSections) {
                if (uiState.gridItems.isNotEmpty() || uiState.groupedSections.isEmpty()) {
                    uiState.gridItems
                } else {
                    buildList {
                        uiState.groupedSections.forEach { section ->
                            add(GalleryGridItem.DateHeader(section.dateLabel))
                            section.items.forEach { add(GalleryGridItem.MediaTile(it)) }
                        }
                    }
                }
            }

            LazyVerticalGrid(
                state = gridState,
                columns = GridCells.Fixed(uiState.gridColumns),
                contentPadding = PaddingValues(tileMetrics.spacing),
                horizontalArrangement = Arrangement.spacedBy(tileMetrics.spacing),
                verticalArrangement = Arrangement.spacedBy(tileMetrics.spacing),
                modifier = Modifier
                    .weight(1f)
                    .galleryPinchToResizeGrid(
                        currentColumns = uiState.gridColumns,
                        onColumnsChanged = { nextCols ->
                            onSetGridColumns(nextCols)
                        },
                        onPreviewScaleChanged = { scale ->
                            gestureScope.launch {
                                if (scale == 1f) {
                                    pinchPreviewScale.animateTo(1f, animationSpec = tween(durationMillis = 120))
                                } else {
                                    pinchPreviewScale.snapTo(scale)
                                }
                            }
                        }
                    )
                    .clipToBounds()
                    .graphicsLayer {
                        val s = pinchPreviewScale.value
                        scaleX = s
                        scaleY = s
                    }
            ) {
                items(
                    items = gridItems,
                    key = { gridItem ->
                        when (gridItem) {
                            is GalleryGridItem.DateHeader -> "header_${gridItem.dateLabel}"
                            is GalleryGridItem.MediaTile -> gridItem.entry.media.mediaStoreId
                        }
                    },
                    contentType = { gridItem ->
                        when (gridItem) {
                            is GalleryGridItem.DateHeader -> "date_header"
                            is GalleryGridItem.MediaTile -> "media_tile"
                        }
                    },
                    span = { gridItem ->
                        when (gridItem) {
                            is GalleryGridItem.DateHeader -> GridItemSpan(maxLineSpan)
                            is GalleryGridItem.MediaTile -> GridItemSpan(1)
                        }
                    }
                ) { gridItem ->
                    when (gridItem) {
                        is GalleryGridItem.DateHeader -> Text(
                            text = gridItem.dateLabel,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.animateItem().padding(horizontal = 8.dp, vertical = 8.dp)
                        )
                        is GalleryGridItem.MediaTile -> {
                            val entry = gridItem.entry
                            val isSelected = entry.media.mediaStoreId in uiState.selectedIds
                            MediaGridTile(
                                entry = entry,
                                isSelected = isSelected,
                                metrics = tileMetrics,
                                modifier = Modifier.animateItem(),
                                onClick = {
                                    if (hasSelection) onToggleSelect(entry.media.mediaStoreId)
                                    else onOpenViewer(entry.media)
                                },
                                onLongClick = { onToggleSelect(entry.media.mediaStoreId) }
                            )
                        }
                    }
                }
            }
        }
    }

    pendingBackupIdsForDialog?.let { idsToBackup ->
        BackupTargetPickerDialog(
            itemCount = idsToBackup.size,
            albumPickerStateFlow = albumPickerStateFlow,
            onRefreshAlbums = onRefreshAlbums,
            onConfirm = { target ->
                pendingBackupIdsForDialog = null
                onStartBackup(idsToBackup, target)
            },
            onDismiss = { pendingBackupIdsForDialog = null }
        )
    }

    pendingFreeUpDialog?.let { dialog ->
        val mb = String.format(Locale.forLanguageTag("id-ID"), "%.1f", dialog.bytes / (1024.0 * 1024.0))
        val message = when {
            dialog.fromSelection && dialog.skippedSelectedCount > 0 -> stringResource(
                R.string.free_up_dialog_message_selected_skipped,
                dialog.items.size,
                mb,
                dialog.skippedSelectedCount
            )
            dialog.fromSelection -> stringResource(
                R.string.free_up_dialog_message_selected,
                dialog.items.size,
                mb
            )
            else -> stringResource(
                R.string.free_up_dialog_message,
                dialog.items.size,
                mb
            )
        }
        AlertDialog(
            onDismissRequest = { pendingFreeUpDialog = null },
            title = { Text(stringResource(R.string.free_up_dialog_title)) },
            text = { Text(message) },
            confirmButton = {
                Button(onClick = {
                    val itemsToDelete = dialog.items
                    pendingFreeUpDialog = null
                    onFreeUpSpace(itemsToDelete)
                }) {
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
private fun GallerySyncHeaderAndActions(
    syncProgressFlow: StateFlow<SyncProgress>,
    isSignedIn: Boolean,
    isFreeUpInProgress: Boolean,
    isRecoveringHistory: Boolean,
    pendingIds: List<Long>,
    freeUpTargetsCount: Int,
    onStartBackup: () -> Unit,
    onStopBackup: () -> Unit,
    onOpenFreeUpDialog: () -> Unit,
    onDismissBackupSummary: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val progress by syncProgressFlow.collectAsStateWithLifecycle()

    if (progress.isRunning) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val progressLabel = if (progress.currentBytesTotal > 0L) {
                    val pct = ((progress.currentBytesUploaded * 100L) / progress.currentBytesTotal)
                        .coerceIn(0L, 100L)
                        .toInt()
                    stringResource(
                        R.string.sync_progress_uploading_percent,
                        progress.currentIndex,
                        progress.totalCount,
                        pct,
                        progress.currentFileName
                    )
                } else if (progress.currentFileName.isBlank()) {
                    stringResource(R.string.notif_preparing)
                } else {
                    stringResource(
                        R.string.sync_progress_uploading,
                        progress.currentIndex,
                        progress.totalCount,
                        progress.currentFileName
                    )
                }
                Text(progressLabel, style = MaterialTheme.typography.bodySmall)
                if (progress.totalCount > 0) {
                    LinearProgressIndicator(
                        progress = { progress.currentIndex.toFloat() / progress.totalCount },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    )
                }
            }
            OutlinedButton(onClick = onStopBackup) {
                Text(stringResource(R.string.action_stop_backup))
            }
        }
    } else if (isRecoveringHistory) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            Text(
                stringResource(R.string.sync_recovering_history_banner),
                style = MaterialTheme.typography.bodySmall
            )
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
    } else if (progress.authRequired) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.16f)),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(R.string.sync_auth_expired_banner),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                Row {
                    TextButton(onClick = onDismissBackupSummary) {
                        Text(stringResource(R.string.action_close))
                    }
                    TextButton(onClick = onOpenSettings) {
                        Text(stringResource(R.string.action_relogin))
                    }
                }
            }
        }
    } else if (progress.stoppedByUser || progress.completedCount > 0 || progress.failedCount > 0) {
        Card(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(
                        if (progress.stoppedByUser) R.string.sync_summary_stopped
                        else R.string.sync_summary_done,
                        progress.completedCount,
                        progress.failedCount
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onDismissBackupSummary) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Button(
            onClick = onStartBackup,
            enabled = !progress.isRunning && !isFreeUpInProgress && !isRecoveringHistory &&
                (pendingIds.isNotEmpty() || !isSignedIn),
            modifier = Modifier.weight(1f)
        ) {
            Icon(
                painterResource(R.drawable.ic_cloud_upload),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                if (isSignedIn) stringResource(R.string.action_backup_count, pendingIds.size)
                else stringResource(R.string.action_login_first)
            )
        }

        OutlinedButton(
            onClick = onOpenFreeUpDialog,
            enabled = freeUpTargetsCount > 0 && !progress.isRunning && !isFreeUpInProgress && !isRecoveringHistory
        ) {
            Icon(
                painterResource(R.drawable.ic_delete_sweep),
                contentDescription = null,
                modifier = Modifier.size(18.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.action_free_up_count, freeUpTargetsCount))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridTile(
    entry: MediaItemWithStatus,
    isSelected: Boolean,
    metrics: GridTileMetrics,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val context = LocalContext.current
    val request = remember(entry.media.mediaStoreId, entry.media.dateModifiedSec, entry.media.isVideo) {
        ImageRequest.Builder(context)
            .data(entry.media.contentUri)
            .size(512, 512)
            .memoryCacheKey("grid_${entry.media.mediaStoreId}_${entry.media.dateModifiedSec}")
            .apply { if (entry.media.isVideo) videoFrameMillis(500) }
            .crossfade(false)
            .build()
    }
    val shape = remember(metrics.cornerRadius) { RoundedCornerShape(metrics.cornerRadius) }

    Box(
        modifier = modifier
            .aspectRatio(1f)
            .clip(shape)
            .then(
                if (isSelected) Modifier.border(metrics.selectionBorder, MaterialTheme.colorScheme.primary, shape)
                else Modifier
            )
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
    ) {
        AsyncImage(
            model = request,
            contentDescription = entry.media.displayName,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
        if (entry.media.isVideo) {
            Icon(
                painter = painterResource(R.drawable.ic_play_circle),
                contentDescription = stringResource(R.string.label_video),
                tint = Color.White,
                modifier = Modifier.align(Alignment.Center).size(metrics.playIconSize)
            )
        }
        when (entry.status) {
            SyncStatus.UPLOADING -> Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(metrics.statusBadgePadding)
                    .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    .padding(2.dp)
            ) {
                CircularProgressIndicator(
                    strokeWidth = 2.dp,
                    color = Color.White,
                    modifier = Modifier.size(metrics.spinnerSize)
                )
            }
            SyncStatus.SYNCED -> Icon(
                Icons.Default.CheckCircle,
                contentDescription = stringResource(R.string.status_synced),
                tint = Color(0xFF10B981),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(metrics.statusBadgePadding)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(metrics.statusBadgeSize)
            )
            SyncStatus.FAILED -> Icon(
                painter = painterResource(R.drawable.ic_error),
                contentDescription = stringResource(R.string.status_failed),
                tint = Color(0xFFEF4444),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(metrics.statusBadgePadding)
                    .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                    .size(metrics.statusBadgeSize)
            )
            else -> Unit
        }
    }
}
