package com.m3n54.photosync.ui.settings

import android.app.Application
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.content.pm.ServiceInfo
import android.content.pm.Signature
import android.net.Uri
import androidx.browser.customtabs.CustomTabsService
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.testing.WorkManagerTestInitHelper
import com.m3n54.photosync.InMemoryAuthStore
import com.m3n54.photosync.LoopbackTokenEndpointPolicy
import com.m3n54.photosync.LoopbackUpdateUrlPolicy
import com.m3n54.photosync.R
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.buildTestIdToken
import com.m3n54.photosync.data.local.FolderAlbumEntity
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.local.SyncStatus
import com.m3n54.photosync.data.local.SyncedItemEntity
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.data.remote.AppUpdateClient
import com.m3n54.photosync.data.update.ApkInstallerHelper
import com.m3n54.photosync.domain.SyncProgress
import com.m3n54.photosync.service.BackupProgressBus
import com.m3n54.photosync.sha256Hex
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationException
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import java.io.IOException
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class SettingsViewModelTest {

    private val dispatcher = UnconfinedTestDispatcher()
    private lateinit var app: Application
    private lateinit var db: SyncDatabase

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        app = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().build())
        db = Room.inMemoryDatabaseBuilder(app, SyncDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor { it.run() }
            .setTransactionExecutor { it.run() }
            .build()
        BackupProgressBus.resetAll()
    }

    @After
    fun teardown() {
        BackupProgressBus.resetAll()
        db.close()
        Dispatchers.resetMain()
    }

    private fun buildVm(): Pair<SettingsViewModel, GoogleAuthManager> {
        val store = InMemoryAuthStore()
        val auth = GoogleAuthManager(
            context = app,
            authStore = store,
            httpClient = OkHttpClient(),
            ioDispatcher = dispatcher,
            tokenEndpointPolicy = LoopbackTokenEndpointPolicy
        )
        val vm = SettingsViewModel(
            appContext = app,
            authManager = auth,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            prefsStore = SyncPreferencesStore.getInstance(app),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
            progressBus = BackupProgressBus,
            ioDispatcher = dispatcher
        )
        return vm to auth
    }

    private fun releaseJsonWithSha(
        tag: String,
        name: String,
        body: String,
        apkName: String,
        apkUrl: String,
        apkSize: Int,
        shaUrl: String
    ): String = """
        {
          "tag_name": "$tag",
          "name": "$name",
          "body": "$body",
          "html_url": "https://github.com/m3n54/photo-sync/releases/tag/$tag",
          "draft": false,
          "prerelease": false,
          "assets": [
            {
              "name": "$apkName.sha256",
              "browser_download_url": "$shaUrl",
              "size": 90,
              "content_type": "text/plain"
            },
            {
              "name": "$apkName",
              "browser_download_url": "$apkUrl",
              "size": $apkSize,
              "content_type": "application/vnd.android.package-archive"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun resetSyncHistoryIsBlockedWhileSyncActiveAndWipesDbWhenIdle() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val (vm, auth) = buildVm()
        assertTrue(BackupProgressBus.tryAcquire())
        vm.resetSyncHistory()
        assertEquals(1, db.syncItemDao().getAll().size)

        BackupProgressBus.release()
        vm.resetSyncHistory()
        assertEquals(0, db.syncItemDao().getAll().size)
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
        vm.viewModelScope.cancel()
        auth.dispose()
    }

    @Test
    fun signOutWipesLocalSyncTablesAndAuthState() = runTest {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))

        val (vm, auth) = buildVm()
        vm.signOut()

        assertFalse(vm.uiState.value.isSignedIn)
        assertEquals(0, db.syncItemDao().getAll().size)
        assertEquals(null, db.folderAlbumDao().getByBucket("Camera"))
        vm.viewModelScope.cancel()
        auth.dispose()
    }

    @Test
    fun signOutWipesDbAndProgressBeforeRevokeEvenWhenRevokeFailsAndScopeIsCancelled() = runBlocking {
        db.syncItemDao().upsert(
            SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
        )
        db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))
        BackupProgressBus.update(SyncProgress(isRunning = false, completedCount = 3, totalCount = 3))

        val store = InMemoryAuthStore()
        val serviceConfig = AuthorizationServiceConfiguration(
            Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
            Uri.parse("https://oauth2.googleapis.com/token")
        )
        val authReq = AuthorizationRequest.Builder(
            serviceConfig,
            "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE,
            Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val authResp = AuthorizationResponse.Builder(authReq).setAuthorizationCode("c").build()
        val state = AuthState(authResp, null as AuthorizationException?)
        val tokenResp = TokenResponse.Builder(
            TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code")
                .setAuthorizationCode("c")
                .setRedirectUri(Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect"))
                .build()
        )
            .setAccessToken("at-secret")
            .setRefreshToken("rt-secret")
            .setAccessTokenExpirationTime(System.currentTimeMillis() + 60_000L)
            .build()
        state.update(tokenResp, null)
        store.saveAuthState(state)
        store.saveUserEmail("old@example.com")
        store.saveAccountSub("sub-old")

        val revokeAttempted = CompletableDeferred<Unit>()
        var dbCountAtRevokeCall = -1
        var albumAtRevokeCall: FolderAlbumEntity? = FolderAlbumEntity("stub", "stub", "stub", 0L)
        var progressAtRevokeCall: SyncProgress? = null
        lateinit var vmRef: SettingsViewModel

        val failingClient = OkHttpClient.Builder()
            .addInterceptor {
                runBlocking {
                    dbCountAtRevokeCall = db.syncItemDao().getAll().size
                    albumAtRevokeCall = db.folderAlbumDao().getByBucket("Camera")
                }
                progressAtRevokeCall = BackupProgressBus.progress.value
                vmRef.viewModelScope.cancel()
                revokeAttempted.complete(Unit)
                throw IOException("offline during revoke")
            }
            .build()

        val auth = GoogleAuthManager(app, store, failingClient, ioDispatcher = dispatcher)
        val vm = SettingsViewModel(
            appContext = app,
            authManager = auth,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            prefsStore = SyncPreferencesStore.getInstance(app),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
            progressBus = BackupProgressBus,
            ioDispatcher = dispatcher
        )
        vmRef = vm
        assertTrue(vm.uiState.value.isSignedIn)

        vm.signOut()
        withTimeout(5_000L) { revokeAttempted.await() }

        assertEquals(0, dbCountAtRevokeCall)
        assertNull(albumAtRevokeCall)
        assertEquals(SyncProgress(), progressAtRevokeCall)
        assertFalse(vm.uiState.value.isSignedIn)
        assertEquals(0, db.syncItemDao().getAll().size)
        assertNull(db.folderAlbumDao().getByBucket("Camera"))
        assertEquals(SyncProgress(), BackupProgressBus.progress.value)
        auth.dispose()
    }

    @Test
    fun handleAuthResponseWithAccountChangedWipesDbBeforePublishingNewAccountSession() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/").toString().trimEnd('/')
            val serviceConfig = AuthorizationServiceConfiguration(
                Uri.parse("$baseUrl/auth"),
                Uri.parse("$baseUrl/token")
            )
            val authReq = AuthorizationRequest.Builder(
                serviceConfig,
                "123-abc.apps.googleusercontent.com",
                ResponseTypeValues.CODE,
                Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
            ).build()
            val authResp = AuthorizationResponse.Builder(authReq).setAuthorizationCode("code-2").build()
            val idToken = buildTestIdToken(
                sub = "sub-new",
                email = "new@example.com",
                aud = "123-abc.apps.googleusercontent.com",
                nonce = authReq.nonce
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .addHeader("Content-Type", "application/json")
                    .setBody(
                        """{"access_token":"new-at","refresh_token":"new-rt","token_type":"Bearer","expires_in":3600,"id_token":"$idToken"}"""
                    )
            )

            val store = InMemoryAuthStore()
            store.saveAccountSub("sub-old")
            store.saveUserEmail("old@example.com")
            db.syncItemDao().upsert(
                SyncedItemEntity(1L, "fp", "Camera", "image/jpeg", 10L, SyncStatus.SYNCED, "g1", "a1", null, 1L, "sha-1")
            )
            db.folderAlbumDao().upsert(FolderAlbumEntity("Camera", "a1", "Camera", 1L))
            BackupProgressBus.update(SyncProgress(isRunning = false, completedCount = 2, totalCount = 2))

            val auth = GoogleAuthManager(
                context = app,
                authStore = store,
                httpClient = OkHttpClient(),
                ioDispatcher = dispatcher,
                tokenEndpointPolicy = LoopbackTokenEndpointPolicy
            )
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                progressBus = BackupProgressBus,
                ioDispatcher = dispatcher
            )

            vm.handleAuthResponse(authResp.toIntent())
            withTimeout(5_000L) {
                vm.uiState.first { it.statusMessage != null }
            }

            assertTrue(vm.uiState.value.isSignedIn)
            assertEquals("new@example.com", vm.uiState.value.email)
            assertEquals(0, db.syncItemDao().getAll().size)
            assertNull(db.folderAlbumDao().getByBucket("Camera"))
            assertFalse(store.hasPendingAccountDbWipe())
            assertEquals(SyncProgress(), BackupProgressBus.progress.value)
            vm.viewModelScope.cancel()
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun refreshSessionUpdatesResolvedBrowserNameAfterBrowserInstall() = runTest {
        val (vm, auth) = buildVm()
        assertNull(vm.uiState.value.resolvedBrowserName)

        val operaPkg = "com.opera.browser"
        val activityComponent = ComponentName(operaPkg, "com.opera.OperaActivity")
        val serviceComponent = ComponentName(operaPkg, "com.opera.CustomTabsService")
        val operaAppInfo = ApplicationInfo().apply {
            packageName = operaPkg
        }
        @Suppress("DEPRECATION")
        val pkgInfo = PackageInfo().apply {
            packageName = operaPkg
            versionName = "80.0"
            applicationInfo = operaAppInfo
            signatures = arrayOf(Signature("01020304"))
            activities = arrayOf(
                ActivityInfo().apply {
                    packageName = operaPkg
                    name = activityComponent.className
                    applicationInfo = operaAppInfo
                }
            )
            services = arrayOf(
                ServiceInfo().apply {
                    packageName = operaPkg
                    name = serviceComponent.className
                    applicationInfo = operaAppInfo
                }
            )
        }
        val shadowPm = Shadows.shadowOf(app.packageManager)
        shadowPm.installPackage(pkgInfo)
        val browserResolve = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = operaPkg
                name = activityComponent.className
                applicationInfo = operaAppInfo
            }
            filter = IntentFilter(android.content.Intent.ACTION_VIEW).apply {
                addCategory(android.content.Intent.CATEGORY_DEFAULT)
                addCategory(android.content.Intent.CATEGORY_BROWSABLE)
                addDataScheme("http")
                addDataScheme("https")
            }
        }
        val browserQueryIntent = android.content.Intent()
            .setAction(android.content.Intent.ACTION_VIEW)
            .addCategory(android.content.Intent.CATEGORY_BROWSABLE)
            .setData(Uri.fromParts("http", "", null))
        @Suppress("DEPRECATION")
        shadowPm.addResolveInfoForIntent(browserQueryIntent, browserResolve)

        val customTabsResolve = ResolveInfo().apply {
            serviceInfo = ServiceInfo().apply {
                packageName = operaPkg
                name = serviceComponent.className
                applicationInfo = operaAppInfo
            }
        }
        @Suppress("DEPRECATION")
        shadowPm.addResolveInfoForIntent(
            android.content.Intent(CustomTabsService.ACTION_CUSTOM_TABS_CONNECTION).setPackage(operaPkg),
            customTabsResolve
        )

        vm.refreshSession()

        assertEquals("Opera", vm.uiState.value.resolvedBrowserName)
        vm.viewModelScope.cancel()
        auth.dispose()
    }

    @Test
    fun checkForUpdatesReportsAvailableDownloadsAndTransitionsToReadyToInstall() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(512) { 1 }
            val apkUrl = server.url("/download/photo-sync.apk").toString()
            val shaUrl = server.url("/download/photo-sync.apk.sha256").toString()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJsonWithSha("v9.0.0", "Photo Sync v9.0.0", "Perbaikan performa", "photo-sync.apk", apkUrl, apkBytes.size, shaUrl)
                )
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("${sha256Hex(apkBytes)}  photo-sync.apk\n"))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(apkBytes)))

            val updateClient = AppUpdateClient(
                httpClient = OkHttpClient(),
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = dispatcher,
                urlPolicy = LoopbackUpdateUrlPolicy
            )
            val store = InMemoryAuthStore()
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            val available = withTimeout(5_000L) {
                vm.uiState.first { it.updateState !is AppUpdateState.Checking }.updateState
            }
            assertTrue(available is AppUpdateState.Available)
            assertEquals("v9.0.0", (available as AppUpdateState.Available).info.versionTag)

            vm.downloadUpdate()
            val ready = withTimeout(5_000L) {
                vm.uiState.first { it.updateState is AppUpdateState.ReadyToInstall }.updateState
            }
            assertTrue(ready is AppUpdateState.ReadyToInstall)
            val readyFile = (ready as AppUpdateState.ReadyToInstall).apkFile
            assertEquals(ApkInstallerHelper.targetApkFile(app).canonicalPath, readyFile.canonicalPath)
            assertTrue(readyFile.exists())

            vm.dismissUpdateDialog()
            assertEquals(AppUpdateState.Idle, vm.uiState.value.updateState)
            vm.viewModelScope.cancel()
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun checkForUpdatesHandlesNetworkErrorCleanly() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(503))
            val updateClient = AppUpdateClient(
                httpClient = OkHttpClient(),
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = dispatcher,
                urlPolicy = LoopbackUpdateUrlPolicy
            )
            val store = InMemoryAuthStore()
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            val finalState = withTimeout(5_000L) {
                vm.uiState.first { it.updateState !is AppUpdateState.Checking }.updateState
            }
            assertTrue(finalState is AppUpdateState.Error)
            vm.viewModelScope.cancel()
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun unexpectedIoExceptionMapsToGenericIndonesianMessageWithoutLeakingDetails() = runBlocking {
        val rawDetail = "internal-host.local:5432"
        val failingClient = OkHttpClient.Builder()
            .addInterceptor { throw IOException(rawDetail) }
            .build()
        val updateClient = AppUpdateClient(
            httpClient = failingClient,
            latestReleaseUrl = "https://api.github.com/repos/m3n54/photo-sync/releases/latest",
            currentVersionName = "1.0.0",
            ioDispatcher = dispatcher
        )
        val store = InMemoryAuthStore()
        val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
        val vm = SettingsViewModel(
            appContext = app,
            authManager = auth,
            authStore = store,
            syncItemDao = db.syncItemDao(),
            folderAlbumDao = db.folderAlbumDao(),
            prefsStore = SyncPreferencesStore.getInstance(app),
            mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
            progressBus = BackupProgressBus,
            appUpdateClient = updateClient,
            ioDispatcher = dispatcher
        )

        vm.checkForUpdates()
        val errorState = withTimeout(5_000L) {
            vm.uiState.first { it.updateState !is AppUpdateState.Checking }.updateState
        } as AppUpdateState.Error
        assertEquals(app.getString(R.string.settings_update_check_failed), errorState.message)
        assertFalse(errorState.message.contains(rawDetail))
        vm.viewModelScope.cancel()
        auth.dispose()
    }

    @Test
    fun installMessagesPopulateReadyToInstallStateInsideDialog() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val apkBytes = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(256) { 2 }
            val apkUrl = server.url("/download/photo-sync.apk").toString()
            val shaUrl = server.url("/download/photo-sync.apk.sha256").toString()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJsonWithSha("v9.1.0", "Photo Sync v9.1.0", "Catatan", "photo-sync.apk", apkUrl, apkBytes.size, shaUrl)
                )
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("${sha256Hex(apkBytes)}  photo-sync.apk\n"))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(apkBytes)))

            val updateClient = AppUpdateClient(
                httpClient = OkHttpClient(),
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = dispatcher,
                urlPolicy = LoopbackUpdateUrlPolicy
            )
            val store = InMemoryAuthStore()
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            withTimeout(5_000L) {
                vm.uiState.first { it.updateState is AppUpdateState.Available }
            }
            vm.downloadUpdate()
            withTimeout(5_000L) {
                vm.uiState.first { it.updateState is AppUpdateState.ReadyToInstall }
            }
            assertTrue(vm.uiState.value.updateState is AppUpdateState.ReadyToInstall)
            assertNull((vm.uiState.value.updateState as AppUpdateState.ReadyToInstall).installMessage)

            vm.notifyInstallPermissionNeeded()
            val afterPerm = vm.uiState.value.updateState as AppUpdateState.ReadyToInstall
            assertTrue(!afterPerm.installMessage.isNullOrBlank())
            assertTrue(afterPerm.installMessage!!.contains("Izinkan dari sumber ini"))

            vm.notifyInstallError("Gagal membuka installer.")
            val afterErr = vm.uiState.value.updateState as AppUpdateState.ReadyToInstall
            assertEquals("Gagal membuka installer.", afterErr.installMessage)
            vm.viewModelScope.cancel()
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun cancelDownloadResetsDownloadingBackToAvailable() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val chunk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64 * 1024) { 1 }
            val apkUrl = server.url("/download/slow.apk").toString()
            val shaUrl = server.url("/download/slow.apk.sha256").toString()
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    releaseJsonWithSha("v9.2.0", "Photo Sync v9.2.0", "Slow download", "slow.apk", apkUrl, chunk.size, shaUrl)
                )
            )
            server.enqueue(MockResponse().setResponseCode(200).setBody("${sha256Hex(chunk)}  slow.apk\n"))
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(chunk))
                    .throttleBody(1024L, 500L, TimeUnit.MILLISECONDS)
            )

            val startedDownload = CompletableDeferred<Unit>()
            val trackingClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (chain.request().url.encodedPath == "/download/slow.apk") {
                        startedDownload.complete(Unit)
                    }
                    chain.proceed(chain.request())
                }
                .build()
            val updateClient = AppUpdateClient(
                httpClient = trackingClient,
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = Dispatchers.IO,
                urlPolicy = LoopbackUpdateUrlPolicy
            )
            val store = InMemoryAuthStore()
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            withTimeout(5_000L) {
                vm.uiState.first { it.updateState is AppUpdateState.Available }
            }
            assertTrue(vm.uiState.value.updateState is AppUpdateState.Available)

            vm.downloadUpdate()
            startedDownload.await()
            assertTrue(vm.uiState.value.updateState is AppUpdateState.Downloading)

            vm.cancelDownload()
            val afterCancel = vm.uiState.value.updateState
            assertTrue(afterCancel is AppUpdateState.Available)
            assertEquals("v9.2.0", (afterCancel as AppUpdateState.Available).info.versionTag)
            vm.viewModelScope.cancel()
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun cancelThenImmediateRetryDoesNotLetStaleJobClobberActiveDownload() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val chunk = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(64 * 1024) { 1 }
            val apkUrl = server.url("/download/retry.apk").toString()
            val shaUrl = server.url("/download/retry.apk.sha256").toString()
            val shaBody = "${sha256Hex(chunk)}  retry.apk\n"
            val releaseJson = releaseJsonWithSha("v9.3.0", "Photo Sync v9.3.0", "Retry test", "retry.apk", apkUrl, chunk.size, shaUrl)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return when (request.path) {
                        "/latest" -> MockResponse().setResponseCode(200).setBody(releaseJson)
                        "/download/retry.apk.sha256" -> MockResponse().setResponseCode(200).setBody(shaBody)
                        "/download/retry.apk" -> MockResponse()
                            .setResponseCode(200)
                            .setBody(Buffer().write(chunk))
                            .throttleBody(1024L, 500L, TimeUnit.MILLISECONDS)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val firstStarted = CompletableDeferred<Unit>()
            val secondStarted = CompletableDeferred<Unit>()
            var attempt = 0
            val trackingClient = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (chain.request().url.encodedPath == "/download/retry.apk") {
                        attempt += 1
                        if (attempt == 1) firstStarted.complete(Unit)
                        else secondStarted.complete(Unit)
                    }
                    chain.proceed(chain.request())
                }
                .build()
            val updateClient = AppUpdateClient(
                httpClient = trackingClient,
                latestReleaseUrl = server.url("/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = Dispatchers.IO,
                urlPolicy = LoopbackUpdateUrlPolicy
            )
            val store = InMemoryAuthStore()
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            try {
                val vm = SettingsViewModel(
                    appContext = app,
                    authManager = auth,
                    authStore = store,
                    syncItemDao = db.syncItemDao(),
                    folderAlbumDao = db.folderAlbumDao(),
                    prefsStore = SyncPreferencesStore.getInstance(app),
                    mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                    progressBus = BackupProgressBus,
                    appUpdateClient = updateClient,
                    ioDispatcher = dispatcher
                )

                vm.checkForUpdates()
                withTimeout(5_000L) {
                    vm.uiState.first { it.updateState is AppUpdateState.Available }
                }

                vm.downloadUpdate()
                withTimeout(5_000L) { firstStarted.await() }
                assertTrue(vm.uiState.value.updateState is AppUpdateState.Downloading)

                vm.cancelDownload()
                vm.downloadUpdate()
                withTimeout(5_000L) { secondStarted.await() }

                kotlinx.coroutines.delay(150L)
                assertTrue(vm.uiState.value.updateState is AppUpdateState.Downloading)
                vm.cancelDownload()
                vm.viewModelScope.cancel()
            } finally {
                auth.dispose()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun checkForUpdatesHandles404NoReleasePublishedWithoutError() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(404))
            server.enqueue(MockResponse().setResponseCode(200).setBody("[]"))
            val updateClient = AppUpdateClient(
                httpClient = OkHttpClient(),
                latestReleaseUrl = server.url("/repos/m3n54/photo-sync/releases/latest").toString(),
                currentVersionName = "1.0.0",
                ioDispatcher = dispatcher,
                urlPolicy = LoopbackUpdateUrlPolicy
            )
            val store = InMemoryAuthStore()
            val auth = GoogleAuthManager(app, store, OkHttpClient(), ioDispatcher = dispatcher)
            val vm = SettingsViewModel(
                appContext = app,
                authManager = auth,
                authStore = store,
                syncItemDao = db.syncItemDao(),
                folderAlbumDao = db.folderAlbumDao(),
                prefsStore = SyncPreferencesStore.getInstance(app),
                mediaCacheRepo = MediaCacheRepository(MediaStoreRepository(app.contentResolver, dispatcher)),
                progressBus = BackupProgressBus,
                appUpdateClient = updateClient,
                ioDispatcher = dispatcher
            )

            vm.checkForUpdates()
            val resultState = withTimeout(5_000L) {
                vm.uiState.first { it.updateState !is AppUpdateState.Checking }.updateState
            }
            assertEquals(AppUpdateState.NoReleasePublished("1.0.0"), resultState)
            vm.viewModelScope.cancel()
            auth.dispose()
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun resetSyncHistoryAfterViewModelScopeCancelledDoesNotLeakBackupProgressBus() = runTest {
        val (vm, auth) = buildVm()
        vm.viewModelScope.cancel()

        vm.resetSyncHistory()

        assertFalse(BackupProgressBus.isSyncActive())
        assertTrue(BackupProgressBus.tryAcquire())
        BackupProgressBus.release()
        auth.dispose()
    }
}
