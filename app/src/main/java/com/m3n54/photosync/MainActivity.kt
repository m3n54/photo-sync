package com.m3n54.photosync

import android.app.Activity
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.ui.gallery.FreeUpEvent
import com.m3n54.photosync.ui.gallery.GalleryScreen
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.navigation.GalleryRoute
import com.m3n54.photosync.ui.navigation.SettingsRoute
import com.m3n54.photosync.ui.navigation.StorageRoute
import com.m3n54.photosync.ui.navigation.ViewerRoute
import com.m3n54.photosync.ui.settings.SettingsEvent
import com.m3n54.photosync.ui.settings.SettingsScreen
import com.m3n54.photosync.ui.settings.SettingsViewModel
import com.m3n54.photosync.ui.storage.StorageManagerScreen
import com.m3n54.photosync.ui.storage.StorageManagerViewModel
import com.m3n54.photosync.ui.theme.PhotoSyncTheme
import com.m3n54.photosync.ui.viewer.MediaViewerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PhotoSyncApp).container

        setContent {
            PhotoSyncTheme {
                val navController = rememberNavController()
                val galleryVm: GalleryViewModel = viewModel(factory = container.viewModelFactory)

                var hasMediaPermission by remember {
                    mutableStateOf(MediaPermissionsHelper.hasMediaPermissions(this))
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    val granted = MediaPermissionsHelper.hasMediaPermissions(this)
                    hasMediaPermission = granted
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this))
                    if (granted) {
                        galleryVm.refreshGallery()
                        container.triggerPendingRecoveryAfterPermission()
                    }
                }

                val deleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    galleryVm.onSystemDeleteResult(result.resultCode == Activity.RESULT_OK)
                }

                val recoverableDeleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    galleryVm.onRecoverableDeleteResult(result.resultCode == Activity.RESULT_OK)
                }

                LaunchedEffect(galleryVm) {
                    galleryVm.freeUpEvents.collect { event ->
                        when (event) {
                            is FreeUpEvent.LaunchSystemDelete -> {
                                runCatching {
                                    deleteLauncher.launch(
                                        IntentSenderRequest.Builder(event.intentSender).build()
                                    )
                                }.onFailure {
                                    galleryVm.onSystemDeleteLaunchFailed()
                                }
                            }
                            is FreeUpEvent.LaunchRecoverableDelete -> {
                                runCatching {
                                    recoverableDeleteLauncher.launch(
                                        IntentSenderRequest.Builder(event.intentSender).build()
                                    )
                                }.onFailure {
                                    galleryVm.onRecoverableDeleteLaunchFailed()
                                }
                            }
                            is FreeUpEvent.ShowToast -> {
                                val text = if (event.formatArgs.isEmpty()) {
                                    getString(event.messageResId)
                                } else {
                                    getString(event.messageResId, *event.formatArgs.toTypedArray())
                                }
                                Toast.makeText(
                                    this@MainActivity,
                                    text,
                                    if (event.longDuration) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    galleryVm.reconcileOrphanedPendingDelete()
                    val granted = MediaPermissionsHelper.hasMediaPermissions(this@MainActivity)
                    hasMediaPermission = granted
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this@MainActivity))
                    if (granted) {
                        galleryVm.refreshGallery()
                        container.triggerPendingRecoveryAfterPermission()
                    } else {
                        container.trimMediaCacheIfUnused(forceClear = true)
                    }
                }

                NavHost(navController = navController, startDestination = GalleryRoute) {
                    composable<GalleryRoute> {
                        val galleryState by galleryVm.uiState.collectAsStateWithLifecycle()
                        val isSignedIn by galleryVm.isSignedIn.collectAsStateWithLifecycle()
                        GalleryScreen(
                            uiState = galleryState,
                            syncProgressFlow = galleryVm.syncProgress,
                            albumPickerStateFlow = galleryVm.albumPickerState,
                            isSignedIn = isSignedIn,
                            hasPermission = hasMediaPermission,
                            onRequestPermission = {
                                permissionLauncher.launch(MediaPermissionsHelper.requiredPermissions())
                            },
                            onOpenAppSettings = {
                                startActivity(MediaPermissionsHelper.createAppSettingsIntent(this@MainActivity))
                            },
                            onSelectBucket = galleryVm::selectBucket,
                            onToggleSelect = galleryVm::toggleSelection,
                            onClearSelection = galleryVm::clearSelection,
                            onOpenViewer = { item ->
                                navController.navigate(ViewerRoute(item.mediaStoreId)) {
                                    launchSingleTop = true
                                }
                            },
                            onRefreshAlbums = galleryVm::refreshAvailableAlbums,
                            onStartBackup = { ids, albumTarget ->
                                galleryVm.startBackup(
                                    ids = ids,
                                    albumTarget = albumTarget,
                                    clearCurrentSelection = true
                                )
                            },
                            onStopBackup = galleryVm::stopBackup,
                            onFreeUpSpace = galleryVm::startFreeUp,
                            onDismissBackupSummary = galleryVm::dismissBackupSummary,
                            onSetGridColumns = galleryVm::setGalleryGridColumns,
                            onOpenStorageManager = {
                                navController.navigate(StorageRoute) {
                                    launchSingleTop = true
                                }
                            },
                            onOpenSettings = {
                                navController.navigate(SettingsRoute) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }
                    composable<StorageRoute> {
                        val storageVm: StorageManagerViewModel = viewModel(factory = container.viewModelFactory)
                        val storageState by storageVm.uiState.collectAsStateWithLifecycle()
                        val isSignedIn by galleryVm.isSignedIn.collectAsStateWithLifecycle()
                        val isSyncRunning by galleryVm.isSyncRunning.collectAsStateWithLifecycle()
                        val isFreeUpInProgress by galleryVm.isFreeUpInProgress.collectAsStateWithLifecycle()
                        val isRecoveringHistory by galleryVm.isRecoveringHistory.collectAsStateWithLifecycle()
                        StorageManagerScreen(
                            uiState = storageState,
                            syncProgressFlow = galleryVm.syncProgress,
                            albumPickerStateFlow = galleryVm.albumPickerState,
                            isSignedIn = isSignedIn,
                            hasPermission = hasMediaPermission,
                            isSyncRunning = isSyncRunning,
                            isFreeUpInProgress = isFreeUpInProgress,
                            isRecoveringHistory = isRecoveringHistory,
                            onRequestPermission = {
                                permissionLauncher.launch(MediaPermissionsHelper.requiredPermissions())
                            },
                            onOpenAppSettings = {
                                startActivity(MediaPermissionsHelper.createAppSettingsIntent(this@MainActivity))
                            },
                            onBack = { navController.popBackStack() },
                            onRefresh = storageVm::refreshMedia,
                            onSelectTab = storageVm::selectTab,
                            onSetFolderSortMode = storageVm::setFolderSortMode,
                            onSetLargeMediaPreset = storageVm::setLargeMediaPreset,
                            onSetLargeVideosOnly = storageVm::setLargeVideosOnly,
                            onStartDuplicateScan = storageVm::startDuplicateScan,
                            onCancelDuplicateScan = storageVm::cancelDuplicateScan,
                            onOpenFolderInGallery = { bucket ->
                                galleryVm.selectBucket(bucket)
                                navController.popBackStack()
                            },
                            onOpenViewer = { item ->
                                galleryVm.ensureItemVisibleInGallery(item.mediaStoreId)
                                navController.navigate(ViewerRoute(item.mediaStoreId)) {
                                    launchSingleTop = true
                                }
                            },
                            onRefreshAlbums = galleryVm::refreshAvailableAlbums,
                            onStartBackup = { ids, albumTarget ->
                                galleryVm.startBackup(
                                    ids = ids,
                                    albumTarget = albumTarget,
                                    clearCurrentSelection = false
                                )
                            },
                            onStopBackup = galleryVm::stopBackup,
                            onFreeUpSpace = { items ->
                                storageVm.prepareForFreeUp(items) { prepared ->
                                    galleryVm.startFreeUp(prepared)
                                }
                            },
                            onOpenSettings = {
                                navController.navigate(SettingsRoute) {
                                    launchSingleTop = true
                                }
                            }
                        )
                    }
                    composable<ViewerRoute> { entry ->
                        val route = entry.toRoute<ViewerRoute>()
                        val galleryState by galleryVm.uiState.collectAsStateWithLifecycle()
                        val isSyncRunning by galleryVm.isSyncRunning.collectAsStateWithLifecycle()
                        val isSignedIn by galleryVm.isSignedIn.collectAsStateWithLifecycle()
                        MediaViewerScreen(
                            items = galleryState.items,
                            initialMediaId = route.mediaId,
                            albumPickerStateFlow = galleryVm.albumPickerState,
                            isSignedIn = isSignedIn,
                            isSyncRunning = isSyncRunning,
                            isFreeUpInProgress = galleryState.isFreeUpInProgress || galleryState.isRecoveringHistory,
                            onBack = { navController.popBackStack() },
                            onRefreshAlbums = galleryVm::refreshAvailableAlbums,
                            onBackupSingle = { id, albumTarget ->
                                galleryVm.startBackup(listOf(id), albumTarget = albumTarget)
                            },
                            onRequireSignIn = {
                                navController.navigate(SettingsRoute) {
                                    launchSingleTop = true
                                }
                            },
                            onDeleteSingle = { item -> galleryVm.startFreeUp(listOf(item)) }
                        )
                    }
                    composable<SettingsRoute> {
                        val settingsVm: SettingsViewModel = viewModel(factory = container.viewModelFactory)
                        val settingsState by settingsVm.uiState.collectAsStateWithLifecycle()
                        val coroutineScope = rememberCoroutineScope()

                        val authLauncher = rememberLauncherForActivityResult(
                            ActivityResultContracts.StartActivityForResult()
                        ) { result ->
                            val data = result.data
                            if (data != null) {
                                settingsVm.handleAuthResponse(data)
                            } else {
                                settingsVm.onAuthCancelled()
                            }
                        }

                        LaunchedEffect(settingsVm) {
                            settingsVm.events.collect { event ->
                                when (event) {
                                    is SettingsEvent.LaunchInstallIntent -> {
                                        runCatching { startActivity(event.intent) }.onFailure {
                                            settingsVm.notifyInstallError(getString(R.string.settings_update_install_error))
                                        }
                                    }
                                }
                            }
                        }

                        LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                            settingsVm.refreshSession()
                        }

                        SettingsScreen(
                            uiState = settingsState,
                            onBack = { navController.popBackStack() },
                            onSelectOAuthBrowser = settingsVm::selectOAuthBrowser,
                            onLoginClick = { allowUnpinned, expectedPackageName ->
                                coroutineScope.launch {
                                    settingsVm.createAuthIntent(
                                        allowUnpinned = allowUnpinned,
                                        expectedPackageName = expectedPackageName
                                    )
                                        .onSuccess { authIntent ->
                                            runCatching { authLauncher.launch(authIntent) }
                                                .onFailure { err ->
                                                    settingsVm.onAuthCancelled()
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        err.message ?: getString(R.string.auth_open_browser_error),
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                }
                                        }
                                        .onFailure { err ->
                                            Toast.makeText(
                                                this@MainActivity,
                                                err.message ?: getString(R.string.auth_open_browser_error),
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                }
                            },
                            onSignOut = settingsVm::signOut,
                            onRecoverBackupHistory = settingsVm::recoverBackupHistory,
                            onToggleAutoBackup = settingsVm::setAutoBackupEnabled,
                            onToggleWifiOnly = settingsVm::setWifiOnly,
                            onToggleRequireCharging = settingsVm::setRequireCharging,
                            onSelectIntervalHours = settingsVm::setIntervalHours,
                            onRunAutoBackupNow = settingsVm::runAutoBackupNow,
                            onToggleMonitorAllFolders = settingsVm::setMonitorAllFolders,
                            onToggleMonitoredFolder = settingsVm::toggleMonitoredFolder,
                            onResetHistory = settingsVm::resetSyncHistory,
                            onCheckForUpdates = settingsVm::checkForUpdates,
                            onDownloadUpdate = settingsVm::downloadUpdate,
                            onCancelDownload = settingsVm::cancelDownload,
                            onInstallUpdate = settingsVm::requestInstallUpdate,
                            onDismissUpdateDialog = settingsVm::dismissUpdateDialog
                        )
                    }
                }
            }
        }
    }
}
