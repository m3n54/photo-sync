package com.m3n54.photosync.ui.viewer

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import com.m3n54.photosync.R
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.domain.BackupAlbumTarget
import com.m3n54.photosync.ui.gallery.AlbumPickerState
import com.m3n54.photosync.ui.gallery.BackupTargetPickerDialog
import com.m3n54.photosync.ui.gallery.MediaItemWithStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaViewerScreen(
    items: List<MediaItemWithStatus>,
    initialMediaId: Long,
    albumPickerStateFlow: StateFlow<AlbumPickerState> = MutableStateFlow(AlbumPickerState()),
    isSignedIn: Boolean = true,
    isSyncRunning: Boolean = false,
    isFreeUpInProgress: Boolean = false,
    onBack: () -> Unit,
    onRefreshAlbums: () -> Unit = {},
    onBackupSingle: (Long, BackupAlbumTarget) -> Unit,
    onRequireSignIn: () -> Unit = {},
    onDeleteSingle: (LocalMediaItem) -> Unit
) {
    var hadItems by remember { mutableStateOf(items.isNotEmpty()) }
    LaunchedEffect(items.isEmpty()) {
        if (items.isNotEmpty()) {
            hadItems = true
        } else if (hadItems) {
            onBack()
        }
    }

    if (items.isEmpty()) {
        Scaffold(
            containerColor = Color.Black,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.6f)),
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                                tint = Color.White
                            )
                        }
                    },
                    title = { Text("", color = Color.White) }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            )
        }
        return
    }

    val initialMatchIndex = remember(initialMediaId) {
        items.indexOfFirst { it.media.mediaStoreId == initialMediaId }
    }
    var hasSyncedInitialPage by remember(initialMediaId) {
        mutableStateOf(initialMatchIndex >= 0)
    }
    val pagerState = rememberPagerState(
        initialPage = initialMatchIndex.coerceAtLeast(0),
        pageCount = { items.size }
    )
    LaunchedEffect(initialMediaId, items) {
        if (!hasSyncedInitialPage) {
            val idx = items.indexOfFirst { it.media.mediaStoreId == initialMediaId }
            if (idx >= 0) {
                hasSyncedInitialPage = true
                if (pagerState.currentPage != idx) {
                    pagerState.scrollToPage(idx)
                }
            }
        }
    }
    val current = items.getOrNull(pagerState.currentPage)
    val settledEntry = items.getOrNull(pagerState.settledPage)
    var itemPendingDelete by remember { mutableStateOf<LocalMediaItem?>(null) }
    var itemIdPendingBackup by remember { mutableStateOf<Long?>(null) }

    // Hoist a single lazily-created ExoPlayer for the whole viewer to avoid MediaCodec exhaustion.
    val appContext = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    var sharedPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var activeVideoUri by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(settledEntry?.media?.mediaStoreId, settledEntry?.media?.isVideo) {
        val settled = settledEntry
        if (settled != null && settled.media.isVideo) {
            val uriString = settled.media.contentUri.toString()
            val player = sharedPlayer ?: ExoPlayer.Builder(appContext).build().also {
                sharedPlayer = it
            }
            if (activeVideoUri != uriString) {
                activeVideoUri = uriString
                player.stop()
                player.setMediaItem(MediaItem.fromUri(uriString))
                player.prepare()
            } else if (player.playbackState == ExoPlayer.STATE_IDLE) {
                player.prepare()
            }
        } else {
            sharedPlayer?.let { player ->
                player.pause()
                player.stop()
                player.clearMediaItems()
            }
            activeVideoUri = null
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                sharedPlayer?.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            sharedPlayer?.release()
            sharedPlayer = null
            activeVideoUri = null
        }
    }

    Scaffold(
        containerColor = Color.Black,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Black.copy(alpha = 0.6f)),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.action_back),
                            tint = Color.White
                        )
                    }
                },
                title = {
                    Text(current?.media?.displayName.orEmpty(), color = Color.White, maxLines = 1)
                }
            )
        },
        bottomBar = {
            if (current != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.78f))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (current.status == SyncStatus.FAILED && !current.errorMessage.isNullOrBlank()) {
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.25f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = current.errorMessage,
                                color = Color.White,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(8.dp)
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "${current.media.bucketName} • ${localizedStatusLabel(current.status)}",
                            color = Color.LightGray,
                            modifier = Modifier.weight(1f)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            when (current.status) {
                                SyncStatus.SYNCED -> {
                                    if (current.canDeleteLocal) {
                                        OutlinedButton(
                                            enabled = !isSyncRunning && !isFreeUpInProgress,
                                            onClick = { itemPendingDelete = current.media }
                                        ) {
                                            Icon(Icons.Default.Delete, contentDescription = null)
                                            Spacer(Modifier.width(6.dp))
                                            Text(stringResource(R.string.viewer_delete_local))
                                        }
                                    }
                                }
                                SyncStatus.LOCAL_DELETED -> Unit
                                else -> {
                                    val isUploading = current.status == SyncStatus.UPLOADING || isSyncRunning
                                    Button(
                                        enabled = !isUploading && !isFreeUpInProgress,
                                        onClick = {
                                            if (isSignedIn) itemIdPendingBackup = current.media.mediaStoreId
                                            else onRequireSignIn()
                                        }
                                    ) {
                                        Icon(
                                            painterResource(R.drawable.ic_cloud_upload),
                                            contentDescription = null,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            when {
                                                current.status == SyncStatus.UPLOADING -> stringResource(R.string.viewer_uploading)
                                                isSyncRunning -> stringResource(R.string.viewer_sync_running)
                                                isSignedIn -> stringResource(R.string.viewer_backup)
                                                else -> stringResource(R.string.viewer_login_first)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    ) { padding ->
        HorizontalPager(
            state = pagerState,
            key = { index -> items.getOrNull(index)?.media?.mediaStoreId ?: index.toLong() },
            modifier = Modifier.fillMaxSize().padding(padding)
        ) { page ->
            val entry = items.getOrNull(page) ?: return@HorizontalPager
            val isActivePage = pagerState.settledPage == page
            if (entry.media.isVideo) {
                val pagePlayer = if (isActivePage && activeVideoUri == entry.media.contentUri.toString()) {
                    sharedPlayer
                } else {
                    null
                }
                VideoPageBox(item = entry.media, player = pagePlayer)
            } else {
                ZoomableImageBox(entry.media)
            }
        }
    }

    itemIdPendingBackup?.let { mediaId ->
        BackupTargetPickerDialog(
            itemCount = 1,
            albumPickerStateFlow = albumPickerStateFlow,
            onRefreshAlbums = onRefreshAlbums,
            onConfirm = { target ->
                itemIdPendingBackup = null
                onBackupSingle(mediaId, target)
            },
            onDismiss = { itemIdPendingBackup = null }
        )
    }

    itemPendingDelete?.let { candidate ->
        AlertDialog(
            onDismissRequest = { itemPendingDelete = null },
            title = { Text(stringResource(R.string.viewer_delete_confirm_title)) },
            text = {
                Text(stringResource(R.string.viewer_delete_confirm_body, candidate.displayName))
            },
            confirmButton = {
                Button(onClick = {
                    val target = candidate
                    itemPendingDelete = null
                    onDeleteSingle(target)
                }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { itemPendingDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }
}

@Composable
private fun localizedStatusLabel(status: SyncStatus): String = when (status) {
    SyncStatus.PENDING -> stringResource(R.string.status_pending)
    SyncStatus.UPLOADING -> stringResource(R.string.status_uploading)
    SyncStatus.SYNCED -> stringResource(R.string.status_synced)
    SyncStatus.FAILED -> stringResource(R.string.status_failed)
    SyncStatus.LOCAL_DELETED -> stringResource(R.string.status_local_deleted)
}

@Composable
private fun ZoomableImageBox(item: LocalMediaItem) {
    var scale by remember(item.mediaStoreId) { mutableFloatStateOf(1f) }
    var offset by remember(item.mediaStoreId) { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { boxSize = it }
            .pointerInput(item.mediaStoreId) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val zoomChange = event.calculateZoom()
                        val panChange = event.calculatePan()
                        val pointerCount = event.changes.count { it.pressed }

                        if (pointerCount >= 2 || scale > 1f) {
                            if (!zoomChange.isFinite() || zoomChange <= 0f || !panChange.x.isFinite() || !panChange.y.isFinite()) {
                                continue
                            }
                            val newScale = (scale * zoomChange).coerceIn(1f, 4f)
                            scale = newScale
                            if (newScale > 1f) {
                                val maxX = (boxSize.width * (newScale - 1f)) / 2f
                                val maxY = (boxSize.height * (newScale - 1f)) / 2f
                                val nextX = (offset.x + panChange.x).coerceIn(-maxX, maxX)
                                val nextY = (offset.y + panChange.y).coerceIn(-maxY, maxY)
                                offset = Offset(nextX, nextY)
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            } else {
                                offset = Offset.Zero
                                if (pointerCount >= 2) {
                                    event.changes.forEach { if (it.positionChanged()) it.consume() }
                                }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center
    ) {
        AsyncImage(
            model = item.contentUri,
            contentDescription = item.displayName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                }
        )
    }
}

@Composable
private fun VideoPageBox(item: LocalMediaItem, player: ExoPlayer?) {
    if (player != null) {
        AndroidView(
            factory = { ctx -> PlayerView(ctx).apply { this.player = player } },
            update = { view -> view.player = player },
            onRelease = { view -> view.player = null },
            modifier = Modifier.fillMaxSize()
        )
    } else {
        val context = LocalContext.current
        val request = remember(item.contentUri) {
            ImageRequest.Builder(context)
                .data(item.contentUri)
                .videoFrameMillis(500)
                .crossfade(true)
                .build()
        }
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            AsyncImage(
                model = request,
                contentDescription = item.displayName,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
            Icon(
                painter = painterResource(R.drawable.ic_play_circle),
                contentDescription = stringResource(R.string.label_video),
                tint = Color.White,
                modifier = Modifier.size(56.dp)
            )
        }
    }
}
