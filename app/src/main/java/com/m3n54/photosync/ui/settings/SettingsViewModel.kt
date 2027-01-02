package com.m3n54.photosync.ui.settings

import android.content.Context
import android.content.Intent
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.m3n54.photosync.BuildConfig
import com.m3n54.photosync.R
import com.m3n54.photosync.auth.AuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncSettings
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.AppUpdateClient
import com.m3n54.photosync.data.remote.AppUpdateInfo
import com.m3n54.photosync.data.remote.UpdateCheckResult
import com.m3n54.photosync.data.remote.UpdateException
import com.m3n54.photosync.data.update.ApkInstallerHelper
import com.m3n54.photosync.domain.OAuthBrowserOption
import com.m3n54.photosync.domain.OAuthClientIdValidator
import com.m3n54.photosync.service.AccountDataCleaner
import com.m3n54.photosync.service.AutoBackupScheduler
import com.m3n54.photosync.service.BackupHistoryRecovery
import com.m3n54.photosync.service.BackupProgressBus
import com.m3n54.photosync.service.BackupRecoveryResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicLong

sealed interface AppUpdateState {
    data object Idle : AppUpdateState
    data object Checking : AppUpdateState
    data class UpToDate(val currentVersion: String) : AppUpdateState
    data class NoReleasePublished(val currentVersion: String) : AppUpdateState
    data class Available(val info: AppUpdateInfo) : AppUpdateState
    data class Downloading(val info: AppUpdateInfo, val progressPercent: Int) : AppUpdateState
    data class ReadyToInstall(
        val info: AppUpdateInfo,
        val apkFile: File,
        val installMessage: String? = null
    ) : AppUpdateState
    data class Error(val message: String) : AppUpdateState
}

data class SettingsUiState(
    val isSignedIn: Boolean = false,
    val email: String? = null,
    val clientId: String = BuildConfig.GOOGLE_CLIENT_ID,
    val isClientIdValid: Boolean = OAuthClientIdValidator.isValid(BuildConfig.GOOGLE_CLIENT_ID),
    val buildRedirectScheme: String = BuildConfig.OAUTH_REDIRECT_SCHEME,
    val availableBrowsers: List<OAuthBrowserOption> = emptyList(),
    val selectedBrowser: OAuthBrowserOption? = null,
    val syncSettings: SyncSettings = SyncSettings(),
    val availableBuckets: List<String> = emptyList(),
    val statusMessage: String? = null,
    val currentVersionName: String = BuildConfig.VERSION_NAME,
    val updateState: AppUpdateState = AppUpdateState.Idle,
    val isRecoveringHistory: Boolean = false,
    val isAuthTransitionInProgress: Boolean = false
) {
    val resolvedBrowserName: String?
        get() = selectedBrowser?.displayName
}

sealed interface SettingsEvent {
    data class LaunchInstallIntent(val intent: Intent) : SettingsEvent
}

class SettingsViewModel(
    private val appContext: Context,
    private val authManager: GoogleAuthManager,
    private val authStore: AuthStore,
    private val prefsStore: SyncPreferencesStore,
    private val mediaCacheRepo: MediaCacheRepository,
    private val progressBus: BackupProgressBus,
    private val accountDataCleaner: AccountDataCleaner,
    private val appUpdateClient: AppUpdateClient? = null,
    private val historyRecovery: BackupHistoryRecovery? = null,
    private val recoveryScope: CoroutineScope? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val verifyDownloadedApk: (File) -> Unit = { apkFile ->
        ApkInstallerHelper.verifyDownloadedApk(appContext, apkFile)
    },
    private val canRequestPackageInstalls: () -> Boolean = {
        ApkInstallerHelper.canRequestPackageInstalls(appContext)
    },
    private val createUnknownSourcesIntent: () -> Intent = {
        ApkInstallerHelper.createUnknownSourcesSettingsIntent(appContext)
    },
    private val createApkInstallIntent: (File) -> Intent = { apkFile ->
        ApkInstallerHelper.createInstallIntent(appContext, apkFile)
    }
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        SettingsUiState(
            syncSettings = prefsStore.currentSettings(),
            isRecoveringHistory = historyRecovery?.isRecovering?.value == true
        )
    )
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _events = Channel<SettingsEvent>(Channel.BUFFERED)
    val events: Flow<SettingsEvent> = _events.receiveAsFlow()

    @Volatile
    private var downloadJob: Job? = null
    private val downloadGeneration = AtomicLong(0L)
    private var lastObservedRecoveryEventId: Long = 0L

    init {
        viewModelScope.launch {
            withContext(ioDispatcher) {
                runCatching { authManager.refreshSession() }
            }
            if (authStore.consumeRecoveryFlag()) {
                withContext(NonCancellable + ioDispatcher) {
                    accountDataCleaner.ensureStartupClean()
                }
                _uiState.update {
                    it.copy(
                        statusMessage = appContext.getString(R.string.settings_status_session_reset_corruption)
                    )
                }
            }
        }
        viewModelScope.launch {
            authManager.authSession.collect { session ->
                _uiState.update {
                    it.copy(
                        isSignedIn = session.isSignedIn,
                        email = session.email,
                        availableBrowsers = session.availableBrowsers,
                        selectedBrowser = session.selectedBrowser
                    )
                }
            }
        }
        viewModelScope.launch {
            prefsStore.settings.collect { settings ->
                _uiState.update { it.copy(syncSettings = settings) }
            }
        }
        viewModelScope.launch {
            mediaCacheRepo.mediaFlow
                .map { media -> MediaStoreRepository.extractBuckets(media) }
                .distinctUntilChanged()
                .flowOn(ioDispatcher)
                .collect { buckets ->
                    _uiState.update { it.copy(availableBuckets = buckets) }
                }
        }
        historyRecovery?.let { recovery ->
            viewModelScope.launch {
                recovery.isRecovering.collect { running ->
                    _uiState.update { it.copy(isRecoveringHistory = running) }
                }
            }
            viewModelScope.launch {
                recovery.lastEvent.collect { event ->
                    if (event != null && event.id != lastObservedRecoveryEventId) {
                        lastObservedRecoveryEventId = event.id
                        val message = recoveryMessage(event.result, event.manual)
                        if (message != null) {
                            _uiState.update { it.copy(statusMessage = message) }
                        }
                        recovery.clearLastEvent(event.id)
                    }
                }
            }
        }
    }

    fun refreshSession() {
        viewModelScope.launch {
            withContext(ioDispatcher) {
                runCatching { authManager.refreshSession() }
            }
        }
    }

    fun selectOAuthBrowser(packageName: String) {
        prefsStore.setPreferredOAuthBrowserPackage(packageName)
        refreshSession()
    }

    suspend fun createAuthIntent(
        allowUnpinned: Boolean = false,
        expectedPackageName: String? = null
    ): Result<Intent> = withContext(ioDispatcher) {
        try {
            Result.success(
                authManager.createAuthIntent(
                    allowUnpinned = allowUnpinned,
                    expectedPackageName = expectedPackageName
                )
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun onAuthCancelled() {
        authManager.dispose()
    }

    override fun onCleared() {
        authManager.dispose()
        super.onCleared()
    }

    fun handleAuthResponse(intent: Intent) {
        if (_uiState.value.isAuthTransitionInProgress) return
        _uiState.update { it.copy(isAuthTransitionInProgress = true) }
        viewModelScope.launch {
            try {
                withContext(NonCancellable) {
                    authManager.handleAuthResponse(
                        intent = intent,
                        onBeforePublishAccountSwitch = {
                            accountDataCleaner.wipeAccountData(stopActiveSync = true)
                        }
                    )
                        .onSuccess { outcome ->
                            if (!outcome.accountChanged) {
                                progressBus.clearSummary()
                            } else {
                                historyRecovery?.clearLastEvent()
                            }
                            val currentSettings = prefsStore.currentSettings()
                            if (currentSettings.autoBackupEnabled) {
                                withContext(ioDispatcher) {
                                    AutoBackupScheduler.syncSchedule(appContext, currentSettings)
                                }
                            }
                            val displayAccount = outcome.email
                                ?: appContext.getString(R.string.settings_status_login_connected_fallback)
                            val msg = if (outcome.accountChanged) {
                                appContext.getString(R.string.settings_status_login_success_switched, displayAccount)
                            } else {
                                appContext.getString(R.string.settings_status_login_success, displayAccount)
                            }
                            _uiState.update { it.copy(statusMessage = msg) }
                            if (outcome.accountChanged) {
                                authManager.revokeTokenBestEffort(outcome.previousTokenToRevoke)
                            }
                            runBackupHistoryRecovery(manual = false)
                        }
                        .onFailure { err ->
                            val safeMsg = err.message?.take(120)
                                ?: appContext.getString(R.string.settings_status_auth_failed_fallback)
                            _uiState.update {
                                it.copy(
                                    statusMessage = appContext.getString(R.string.settings_status_login_failed, safeMsg)
                                )
                            }
                        }
                }
            } finally {
                _uiState.update { it.copy(isAuthTransitionInProgress = false) }
            }
        }
    }

    fun recoverBackupHistory() {
        runBackupHistoryRecovery(manual = true)
    }

    private fun runBackupHistoryRecovery(manual: Boolean) {
        val recovery = historyRecovery ?: return
        if (_uiState.value.isRecoveringHistory || recovery.isRecovering.value) return
        if (manual) {
            _uiState.update { it.copy(statusMessage = null) }
        }
        val targetScope = recoveryScope ?: viewModelScope
        val launched = recovery.launchRecovery(scope = targetScope, manual = manual)
        if (launched) {
            _uiState.update { it.copy(isRecoveringHistory = true) }
        }
    }

    private fun recoveryMessage(result: BackupRecoveryResult, manual: Boolean): String? = when (result) {
        is BackupRecoveryResult.Recovered ->
            if (manual || result.recoveredCount > 0) {
                appContext.getString(
                    R.string.settings_status_recover_done,
                    result.recoveredCount,
                    result.freeUpReadyCount,
                    result.remoteCount
                )
            } else {
                null
            }
        BackupRecoveryResult.Busy ->
            if (manual) appContext.getString(R.string.settings_status_recover_busy) else null
        BackupRecoveryResult.AuthRequired ->
            if (manual) appContext.getString(R.string.settings_status_recover_auth) else null
        is BackupRecoveryResult.Failed ->
            if (manual) {
                appContext.getString(
                    R.string.settings_status_recover_failed,
                    result.message?.take(120) ?: appContext.getString(R.string.settings_status_auth_failed_fallback)
                )
            } else {
                null
            }
    }

    fun signOut() {
        if (_uiState.value.isAuthTransitionInProgress) return
        _uiState.update { it.copy(isAuthTransitionInProgress = true) }
        historyRecovery?.clearPendingRecoveryAfterPermission()
        historyRecovery?.clearLastEvent()
        viewModelScope.launch {
            try {
                val (tokenToRevoke, wipedCleanly) = withContext(NonCancellable + ioDispatcher) {
                    val token = authManager.clearLocalAuthForSignOut()
                    val wiped = accountDataCleaner.wipeAccountData(stopActiveSync = true)
                    token to wiped
                }
                _uiState.update {
                    it.copy(statusMessage = appContext.getString(R.string.settings_status_signed_out))
                }
                if (!wipedCleanly) {
                    (recoveryScope ?: viewModelScope).launch(ioDispatcher) {
                        if (progressBus.awaitIdle(15_000L) && !authManager.isSignedIn()) {
                            runCatching { accountDataCleaner.wipeAccountData(stopActiveSync = false) }
                        }
                    }
                }
                withContext(NonCancellable) {
                    authManager.revokeTokenBestEffort(tokenToRevoke)
                }
            } finally {
                _uiState.update { it.copy(isAuthTransitionInProgress = false) }
            }
        }
    }

    fun setAutoBackupEnabled(enabled: Boolean) {
        prefsStore.setAutoBackupEnabled(enabled)
        val settings = prefsStore.currentSettings()
        viewModelScope.launch(ioDispatcher) {
            AutoBackupScheduler.syncSchedule(appContext, settings)
        }
        _uiState.update {
            it.copy(
                statusMessage = appContext.getString(
                    if (enabled) R.string.settings_status_autobackup_enabled
                    else R.string.settings_status_autobackup_disabled
                )
            )
        }
    }

    fun setWifiOnly(wifiOnly: Boolean) {
        prefsStore.setWifiOnly(wifiOnly)
        val settings = prefsStore.currentSettings()
        if (!settings.autoBackupEnabled) return
        viewModelScope.launch(ioDispatcher) {
            AutoBackupScheduler.syncSchedule(appContext, settings)
        }
    }

    fun setRequireCharging(requireCharging: Boolean) {
        prefsStore.setRequireCharging(requireCharging)
        val settings = prefsStore.currentSettings()
        if (!settings.autoBackupEnabled) return
        viewModelScope.launch(ioDispatcher) {
            AutoBackupScheduler.syncSchedule(appContext, settings)
        }
    }

    fun setIntervalHours(hours: Long) {
        prefsStore.setIntervalHours(hours)
        val settings = prefsStore.currentSettings()
        if (!settings.autoBackupEnabled) return
        viewModelScope.launch(ioDispatcher) {
            AutoBackupScheduler.syncSchedule(appContext, settings)
        }
    }

    fun setMonitorAllFolders(monitorAll: Boolean) {
        prefsStore.setMonitorAllFolders(monitorAll)
    }

    fun toggleMonitoredFolder(bucketName: String) {
        prefsStore.toggleMonitoredFolder(bucketName)
    }

    fun runAutoBackupNow() {
        val current = prefsStore.currentSettings()
        val syncActive = progressBus.isSyncActive()
        viewModelScope.launch(ioDispatcher) {
            AutoBackupScheduler.enqueueImmediate(
                context = appContext,
                settings = current,
                isSyncActive = syncActive
            )
        }
        _uiState.update {
            it.copy(
                statusMessage = appContext.getString(
                    if (current.wifiOnly) R.string.settings_status_autobackup_queued_wifi
                    else R.string.settings_status_autobackup_queued
                )
            )
        }
    }

    fun resetSyncHistory() {
        viewModelScope.launch {
            val resetDone = accountDataCleaner.resetSyncHistoryIfIdle()
            _uiState.update {
                it.copy(
                    statusMessage = appContext.getString(
                        if (resetDone) R.string.settings_status_reset_done
                        else R.string.settings_status_reset_blocked
                    )
                )
            }
        }
    }

    fun checkForUpdates() {
        val client = appUpdateClient ?: return
        val current = _uiState.value.updateState
        if (current is AppUpdateState.Checking || current is AppUpdateState.Downloading) return

        _uiState.update { it.copy(updateState = AppUpdateState.Checking, statusMessage = null) }
        viewModelScope.launch {
            try {
                val result = client.checkLatestRelease()
                if (result is UpdateCheckResult.UpToDate || result is UpdateCheckResult.NoReleasePublished) {
                    withContext(ioDispatcher) {
                        ApkInstallerHelper.clearUpdateCache(appContext)
                    }
                }
                _uiState.update {
                    when (result) {
                        is UpdateCheckResult.UpToDate -> it.copy(
                            updateState = AppUpdateState.UpToDate(result.currentVersion)
                        )
                        is UpdateCheckResult.NoReleasePublished -> it.copy(
                            updateState = AppUpdateState.NoReleasePublished(result.currentVersion)
                        )
                        is UpdateCheckResult.UpdateAvailable -> it.copy(
                            updateState = AppUpdateState.Available(result.info)
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (err: Exception) {
                val msg = if (err is UpdateException) {
                    err.message ?: appContext.getString(R.string.settings_update_check_failed)
                } else {
                    appContext.getString(R.string.settings_update_check_failed)
                }
                _uiState.update { it.copy(updateState = AppUpdateState.Error(msg)) }
            }
        }
    }

    fun downloadUpdate() {
        val client = appUpdateClient ?: return
        val available = _uiState.value.updateState as? AppUpdateState.Available ?: return
        val info = available.info
        val generation = downloadGeneration.incrementAndGet()

        _uiState.update { it.copy(updateState = AppUpdateState.Downloading(info, 0)) }
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                val destination = withContext(ioDispatcher) {
                    ApkInstallerHelper.targetApkFile(appContext)
                }
                val apkFile = client.downloadApk(
                    info = info,
                    destinationFile = destination,
                    isStillCurrent = { downloadGeneration.get() == generation },
                    verifyDownloadedApk = verifyDownloadedApk
                ) { pct ->
                    if (downloadGeneration.get() != generation) return@downloadApk
                    _uiState.update { state ->
                        if (downloadGeneration.get() == generation && state.updateState is AppUpdateState.Downloading) {
                            state.copy(updateState = AppUpdateState.Downloading(info, pct))
                        } else {
                            state
                        }
                    }
                }
                if (downloadGeneration.get() == generation) {
                    _uiState.update { state ->
                        if (downloadGeneration.get() == generation) {
                            state.copy(updateState = AppUpdateState.ReadyToInstall(info, apkFile))
                        } else {
                            state
                        }
                    }
                }
            } catch (e: CancellationException) {
                if (downloadGeneration.get() == generation) {
                    _uiState.update { state ->
                        if (downloadGeneration.get() == generation && state.updateState is AppUpdateState.Downloading) {
                            state.copy(updateState = AppUpdateState.Available(info))
                        } else {
                            state
                        }
                    }
                }
                throw e
            } catch (err: Exception) {
                if (downloadGeneration.get() == generation) {
                    val msg = if (err is UpdateException) {
                        err.message ?: appContext.getString(R.string.settings_update_download_failed)
                    } else {
                        appContext.getString(R.string.settings_update_download_failed)
                    }
                    _uiState.update { state ->
                        if (downloadGeneration.get() == generation) {
                            state.copy(updateState = AppUpdateState.Error(msg))
                        } else {
                            state
                        }
                    }
                }
            } finally {
                if (downloadGeneration.get() == generation) {
                    downloadJob = null
                }
            }
        }
        downloadJob = job
        job.start()
    }

    fun cancelDownload() {
        downloadGeneration.incrementAndGet()
        val job = downloadJob
        downloadJob = null
        job?.cancel()
        _uiState.update { state ->
            val current = state.updateState
            if (current is AppUpdateState.Downloading) {
                state.copy(updateState = AppUpdateState.Available(current.info))
            } else {
                state
            }
        }
    }

    fun dismissUpdateDialog() {
        if (_uiState.value.updateState is AppUpdateState.Downloading) return
        _uiState.update { it.copy(updateState = AppUpdateState.Idle) }
    }

    fun requestInstallUpdate(apkFile: File) {
        viewModelScope.launch {
            if (!canRequestPackageInstalls()) {
                notifyInstallPermissionNeeded()
                _events.send(SettingsEvent.LaunchInstallIntent(createUnknownSourcesIntent()))
                return@launch
            }
            try {
                val installIntent = withContext(ioDispatcher) {
                    createApkInstallIntent(apkFile)
                }
                _events.send(SettingsEvent.LaunchInstallIntent(installIntent))
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                val msg = (err as? SecurityException)?.message?.takeIf { it.isNotBlank() }
                    ?: appContext.getString(R.string.settings_update_install_error)
                notifyInstallError(msg)
            }
        }
    }

    fun notifyInstallPermissionNeeded() {
        val msg = appContext.getString(R.string.settings_update_permission_needed)
        _uiState.update { state ->
            val current = state.updateState
            if (current is AppUpdateState.ReadyToInstall) {
                state.copy(updateState = current.copy(installMessage = msg))
            } else {
                state.copy(statusMessage = msg)
            }
        }
    }

    fun notifyInstallError(message: String) {
        val safeMsg = message.take(140)
        _uiState.update { state ->
            val current = state.updateState
            if (current is AppUpdateState.ReadyToInstall) {
                state.copy(updateState = current.copy(installMessage = safeMsg))
            } else {
                state.copy(statusMessage = safeMsg)
            }
        }
    }
}
