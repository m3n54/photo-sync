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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.m3n54.photosync.data.media.LocalMediaItem
import com.m3n54.photosync.data.media.MediaDeleteHelper
import com.m3n54.photosync.data.media.MediaPermissionsHelper
import com.m3n54.photosync.service.BackupForegroundService
import com.m3n54.photosync.ui.gallery.GalleryScreen
import com.m3n54.photosync.ui.gallery.GalleryViewModel
import com.m3n54.photosync.ui.settings.SettingsScreen
import com.m3n54.photosync.ui.settings.SettingsViewModel
import com.m3n54.photosync.ui.theme.PhotoSyncTheme
import com.m3n54.photosync.ui.viewer.MediaViewerScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            PhotoSyncTheme {
                val navController = rememberNavController()
                val galleryVm: GalleryViewModel = viewModel()
                val settingsVm: SettingsViewModel = viewModel()
                val galleryState by galleryVm.uiState.collectAsState()
                val settingsState by settingsVm.uiState.collectAsState()
                val scope = rememberCoroutineScope()

                var hasMediaPermission by remember {
                    mutableStateOf(MediaPermissionsHelper.hasMediaPermissions(this))
                }
                var pendingDeleteIds by remember { mutableStateOf<List<Long>>(emptyList()) }

                val permissionLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    hasMediaPermission = MediaPermissionsHelper.hasMediaPermissions(this)
                    if (hasMediaPermission) {
                        galleryVm.refreshGallery()
                        settingsVm.refreshBuckets()
                    }
                }

                val authLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult()
                ) { result ->
                    val data = result.data ?: return@rememberLauncherForActivityResult
                    scope.launch {
                        settingsVm.authManager.handleAuthResponse(data)
                            .onSuccess { email ->
                                settingsVm.refreshAuthState("Login berhasil: ${email ?: "Terhubung"}")
                            }
                            .onFailure { err ->
                                settingsVm.refreshAuthState("Login gagal: ${err.message}")
                            }
                    }
                }

                val deleteLauncher = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartIntentSenderForResult()
                ) { result ->
                    if (result.resultCode == Activity.RESULT_OK && pendingDeleteIds.isNotEmpty()) {
                        galleryVm.markLocalDeleted(pendingDeleteIds)
                        Toast.makeText(this, "File lokal berhasil dihapus.", Toast.LENGTH_SHORT).show()
                    }
                    pendingDeleteIds = emptyList()
                }

                val triggerFreeUp: (List<LocalMediaItem>) -> Unit = { items ->
                    val uris = items.map { it.contentUri }
                    val ids = items.map { it.mediaStoreId }
                    if (MediaDeleteHelper.requiresSystemDeleteConfirmation()) {
                        pendingDeleteIds = ids
                        val sender = MediaDeleteHelper.createDeleteIntentSender(contentResolver, uris)
                        deleteLauncher.launch(IntentSenderRequest.Builder(sender).build())
                    } else {
                        MediaDeleteHelper.deleteLegacy(contentResolver, uris)
                        galleryVm.markLocalDeleted(ids)
                    }
                }

                LaunchedEffect(hasMediaPermission) {
                    if (hasMediaPermission) {
                        galleryVm.refreshGallery()
                        settingsVm.refreshBuckets()
                    }
                }

                NavHost(navController = navController, startDestination = "gallery") {
                    composable("gallery") {
                        GalleryScreen(
                            uiState = galleryState,
                            isSignedIn = settingsState.isSignedIn,
                            hasPermission = hasMediaPermission,
                            onRequestPermission = {
                                permissionLauncher.launch(MediaPermissionsHelper.requiredPermissions())
                            },
                            onSelectBucket = galleryVm::selectBucket,
                            onToggleSelect = galleryVm::toggleSelection,
                            onClearSelection = galleryVm::clearSelection,
                            onOpenViewer = { item -> navController.navigate("viewer/${item.mediaStoreId}") },
                            onStartBackup = { ids ->
                                BackupForegroundService.startBackup(this@MainActivity, ids.toLongArray())
                                galleryVm.clearSelection()
                            },
                            onFreeUpSpace = triggerFreeUp,
                            onDismissBackupSummary = galleryVm::dismissBackupSummary,
                            onOpenSettings = { navController.navigate("settings") }
                        )
                    }
                    composable("viewer/{mediaId}") { entry ->
                        val mediaId = entry.arguments?.getString("mediaId")?.toLongOrNull() ?: 0L
                        MediaViewerScreen(
                            items = galleryState.items,
                            initialMediaId = mediaId,
                            isSignedIn = settingsState.isSignedIn,
                            onBack = { navController.popBackStack() },
                            onBackupSingle = { id ->
                                BackupForegroundService.startBackup(this@MainActivity, longArrayOf(id))
                            },
                            onRequireSignIn = { navController.navigate("settings") },
                            onDeleteSingle = { item -> triggerFreeUp(listOf(item)) }
                        )
                    }
                    composable("settings") {
                        LaunchedEffect(Unit) { settingsVm.refreshBuckets() }
                        SettingsScreen(
                            uiState = settingsState,
                            onBack = { navController.popBackStack() },
                            onLoginViaOpera = {
                                runCatching { settingsVm.authManager.createAuthIntent() }
                                    .onSuccess { authLauncher.launch(it) }
                                    .onFailure { Toast.makeText(this@MainActivity, it.message, Toast.LENGTH_LONG).show() }
                            },
                            onSignOut = settingsVm::signOut,
                            onSaveClientId = settingsVm::updateClientId,
                            onToggleAutoBackup = settingsVm::setAutoBackupEnabled,
                            onToggleWifiOnly = settingsVm::setWifiOnly,
                            onToggleRequireCharging = settingsVm::setRequireCharging,
                            onSelectIntervalHours = settingsVm::setIntervalHours,
                            onRunAutoBackupNow = settingsVm::runAutoBackupNow,
                            onToggleMonitorAllFolders = settingsVm::setMonitorAllFolders,
                            onToggleMonitoredFolder = settingsVm::toggleMonitoredFolder,
                            onResetHistory = settingsVm::resetSyncHistory
                        )
                    }
                }
            }
        }
    }
}
