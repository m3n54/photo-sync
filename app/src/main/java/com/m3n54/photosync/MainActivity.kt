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
import com.m3n54.photosync.ui.navigation.ViewerRoute
import com.m3n54.photosync.ui.settings.SettingsEvent
import com.m3n54.photosync.ui.settings.SettingsScreen
import com.m3n54.photosync.ui.settings.SettingsViewModel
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
                    hasMediaPermission = MediaPermissionsHelper.hasMediaPermissions(this)
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this))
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

                LaunchedEffect(Unit) {
                    galleryVm.refreshAuthSession()
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    galleryVm.reconcileOrphanedPendingDelete()
                    val granted = MediaPermissionsHelper.hasMediaPermissions(this@MainActivity)
                    hasMediaPermission = granted
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this@MainActivity))
                    if (granted) {
                        galleryVm.refreshGallery()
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
                            onOpenViewer = { item -> navController.navigate(ViewerRoute(item.mediaStoreId)) },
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
                            onOpenSettings = { navController.navigate(SettingsRoute) }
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
                            isFreeUpInProgress = galleryState.isFreeUpInProgress,
                            onBack = { navController.popBackStack() },
                            onRefreshAlbums = galleryVm::refreshAvailableAlbums,
                            onBackupSingle = { id, albumTarget ->
                                galleryVm.startBackup(listOf(id), albumTarget = albumTarget)
                            },
                            onRequireSignIn = { navController.navigate(SettingsRoute) },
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
