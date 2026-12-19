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
import androidx.compose.runtime.mutableStateListOf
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
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.data.media.RecoverableDeleteItem
import com.m3n54.photosync.data.update.ApkInstallerHelper
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.ui.gallery.GalleryScreen
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.settings.SettingsScreen
import com.m3n54.photosync.ui.settings.SettingsViewModel
import com.m3n54.photosync.ui.theme.PhotoSyncTheme
import com.m3n54.photosync.ui.viewer.MediaViewerScreen
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
object GalleryRoute

@Serializable
data class ViewerRoute(val mediaId: Long)

@Serializable
object SettingsRoute

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val container = (application as PhotoSyncApp).container

        setContent {
            PhotoSyncTheme {
                val navController = rememberNavController()
                val galleryVm: GalleryViewModel = viewModel(factory = container.viewModelFactory)
                val settingsVm: SettingsViewModel = viewModel(factory = container.viewModelFactory)
                val coroutineScope = rememberCoroutineScope()

                var hasMediaPermission by remember {
                    mutableStateOf(MediaPermissionsHelper.hasMediaPermissions(this))
                }
                val recoverableQueue = remember { mutableStateListOf<RecoverableDeleteItem>() }
                var activeRecoverableItem by remember { mutableStateOf<RecoverableDeleteItem?>(null) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    hasMediaPermission = MediaPermissionsHelper.hasMediaPermissions(this)
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this))
                    if (hasMediaPermission) {
                        galleryVm.refreshGallery()
                    }
                }

                val authLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data ?: return@rememberLauncherForActivityResult
                    settingsVm.handleAuthResponse(data)
                }

                val deleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    val pending = galleryVm.pendingDeleteIds
                    if (result.resultCode == Activity.RESULT_OK && pending.isNotEmpty()) {
                        galleryVm.markLocalDeleted(pending)
                        Toast.makeText(this, "File lokal berhasil dihapus.", Toast.LENGTH_SHORT).show()
                    }
                    galleryVm.pendingDeleteIds = emptyList()
                }

                lateinit var launchNextRecoverable: () -> Unit
                val recoverableDeleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    val current = activeRecoverableItem
                    activeRecoverableItem = null
                    if (result.resultCode == Activity.RESULT_OK && current != null) {
                        coroutineScope.launch {
                            if (MediaDeleteHelper.deleteSingleLegacyUri(contentResolver, current.contentUri)) {
                                galleryVm.markLocalDeleted(listOf(current.mediaStoreId))
                            }
                            launchNextRecoverable()
                        }
                    } else {
                        launchNextRecoverable()
                    }
                }
                launchNextRecoverable = {
                    if (recoverableQueue.isNotEmpty()) {
                        val next = recoverableQueue.removeAt(0)
                        activeRecoverableItem = next
                        recoverableDeleteLauncher.launch(IntentSenderRequest.Builder(next.intentSender).build())
                    }
                }

                val triggerFreeUp: (List<LocalMediaItem>) -> Unit = { rawItems ->
                    coroutineScope.launch {
                        val verified = galleryVm.verifyEligibleForDelete(rawItems)
                        if (verified.isEmpty()) {
                            Toast.makeText(
                                this@MainActivity,
                                "Tidak ada file valid yang lolos verifikasi penghapusan.",
                                Toast.LENGTH_SHORT
                            ).show()
                            galleryVm.refreshGallery()
                            return@launch
                        }

                        if (MediaDeleteHelper.requiresSystemDeleteConfirmation()) {
                            val batch = verified.take(MediaDeleteHelper.DELETE_BATCH_LIMIT)
                            galleryVm.pendingDeleteIds = batch.map { it.mediaStoreId }
                            runCatching {
                                MediaDeleteHelper.createDeleteIntentSender(
                                    contentResolver,
                                    batch.map { it.contentUri }
                                )
                            }.onSuccess { sender ->
                                deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                            }.onFailure {
                                galleryVm.pendingDeleteIds = emptyList()
                                Toast.makeText(
                                    this@MainActivity,
                                    "Gagal meminta izin penghapusan sistem.",
                                    Toast.LENGTH_SHORT
                                ).show()
                                galleryVm.refreshGallery()
                            }
                        } else {
                            val legacyResult = MediaDeleteHelper.deleteLegacy(contentResolver, verified)
                            if (legacyResult.deletedIds.isNotEmpty()) {
                                galleryVm.markLocalDeleted(legacyResult.deletedIds)
                                Toast.makeText(
                                    this@MainActivity,
                                    "${legacyResult.deletedIds.size} file lokal dihapus.",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                            if (legacyResult.recoverableItems.isNotEmpty()) {
                                recoverableQueue.clear()
                                recoverableQueue.addAll(legacyResult.recoverableItems)
                                launchNextRecoverable()
                            }
                        }
                    }
                }

                LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
                    val granted = MediaPermissionsHelper.hasMediaPermissions(this@MainActivity)
                    hasMediaPermission = granted
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this@MainActivity))
                    if (granted) {
                        galleryVm.refreshGallery()
                    }
                    settingsVm.refreshSession()
                }

                LaunchedEffect(hasMediaPermission) {
                    galleryVm.setPartialAccess(MediaPermissionsHelper.hasPartialMediaPermission(this@MainActivity))
                    if (hasMediaPermission) {
                        galleryVm.refreshGallery()
                    }
                }

                NavHost(navController = navController, startDestination = GalleryRoute) {
                    composable<GalleryRoute> {
                        val galleryState by galleryVm.uiState.collectAsStateWithLifecycle()
                        val authSession by container.authManager.authSession.collectAsStateWithLifecycle()
                        GalleryScreen(
                            uiState = galleryState,
                            isSignedIn = authSession.isSignedIn,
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
                            onStartBackup = { ids ->
                                BackupForegroundService.startBackup(this@MainActivity, ids.toLongArray())
                                galleryVm.clearSelection()
                            },
                            onStopBackup = {
                                BackupForegroundService.stopActiveUserBackup(this@MainActivity)
                            },
                            onFreeUpSpace = triggerFreeUp,
                            onDismissBackupSummary = galleryVm::dismissBackupSummary,
                            onSetGridColumns = galleryVm::setGalleryGridColumns,
                            onOpenSettings = { navController.navigate(SettingsRoute) }
                        )
                    }
                    composable<ViewerRoute> { entry ->
                        val route = entry.toRoute<ViewerRoute>()
                        val galleryState by galleryVm.uiState.collectAsStateWithLifecycle()
                        val authSession by container.authManager.authSession.collectAsStateWithLifecycle()
                        MediaViewerScreen(
                            items = galleryState.items,
                            initialMediaId = route.mediaId,
                            isSignedIn = authSession.isSignedIn,
                            isSyncRunning = galleryState.syncProgress.isRunning,
                            onBack = { navController.popBackStack() },
                            onBackupSingle = { id ->
                                BackupForegroundService.startBackup(this@MainActivity, longArrayOf(id))
                            },
                            onRequireSignIn = { navController.navigate(SettingsRoute) },
                            onDeleteSingle = { item -> triggerFreeUp(listOf(item)) }
                        )
                    }
                    composable<SettingsRoute> {
                        val settingsState by settingsVm.uiState.collectAsStateWithLifecycle()
                        SettingsScreen(
                            uiState = settingsState,
                            onBack = { navController.popBackStack() },
                            onLoginViaOpera = {
                                coroutineScope.launch {
                                    settingsVm.createAuthIntent()
                                        .onSuccess { authLauncher.launch(it) }
                                        .onFailure {
                                            Toast.makeText(this@MainActivity, it.message, Toast.LENGTH_LONG).show()
                                        }
                                }
                            },
                            onSignOut = settingsVm::signOut,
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
                            onInstallUpdate = { apkFile ->
                                if (!ApkInstallerHelper.canRequestPackageInstalls(this@MainActivity)) {
                                    settingsVm.notifyInstallPermissionNeeded()
                                    runCatching {
                                        startActivity(ApkInstallerHelper.createUnknownSourcesSettingsIntent(this@MainActivity))
                                    }.onFailure {
                                        settingsVm.notifyInstallError(getString(R.string.settings_update_install_error))
                                    }
                                } else {
                                    runCatching {
                                        startActivity(ApkInstallerHelper.createInstallIntent(this@MainActivity, apkFile))
                                    }.onFailure {
                                        settingsVm.notifyInstallError(getString(R.string.settings_update_install_error))
                                    }
                                }
                            },
                            onDismissUpdateDialog = settingsVm::dismissUpdateDialog
                        )
                    }
                }
            }
        }
    }
}
