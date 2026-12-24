package com.m3n54.photosync.service

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.m3n54.photosync.InMemoryAuthStore
import com.m3n54.photosync.PhotoSyncApp
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.local.SyncPreferencesStore
import com.m3n54.photosync.data.media.MediaCacheRepository
import com.m3n54.photosync.data.media.MediaStoreRepository
import com.m3n54.photosync.domain.BatchCreateOutcome
import com.m3n54.photosync.domain.BatchUploadItem
import com.m3n54.photosync.domain.PhotosRemoteGateway
import com.m3n54.photosync.domain.RemoteAlbumInfo
import com.m3n54.photosync.domain.UploadResult
import kotlinx.coroutines.test.runTest
import net.openid.appauth.AuthState
import net.openid.appauth.AuthorizationRequest
import net.openid.appauth.AuthorizationResponse
import net.openid.appauth.AuthorizationServiceConfiguration
import net.openid.appauth.ResponseTypeValues
import net.openid.appauth.TokenRequest
import net.openid.appauth.TokenResponse
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.fakes.RoboCursor

@RunWith(RobolectricTestRunner::class)
class AutoBackupWorkerTest {

    private lateinit var app: Application
    private lateinit var progressBus: BackupProgressBus

    @Before
    fun setup() {
        app = ApplicationProvider.getApplicationContext()
        progressBus = BackupProgressBus()
    }

    @After
    fun teardown() {
        progressBus.resetAll()
    }

    @Test
    fun returnsRetryImmediatelyWhenSyncLockHeldAndFailsAfterMaxAttempts() = runTest {
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        val store = InMemoryAuthStore()
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
            android.net.Uri.parse("https://oauth2.googleapis.com/token")
        )
        val req = AuthorizationRequest.Builder(
            serviceConfig, "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE, android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val resp = AuthorizationResponse.Builder(req).setAuthorizationCode("c").build()
        val state = AuthState(resp, null)
        val tok = TokenResponse.Builder(
            TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code").setAuthorizationCode("c")
                .setRedirectUri(android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")).build()
        ).setAccessToken("at").setAccessTokenExpirationTime(System.currentTimeMillis() + 60_000L).build()
        state.update(tok, null)
        store.saveAuthState(state)

        val authManager = GoogleAuthManager(app, store, OkHttpClient())
        val db = SyncDatabase.getInstance(app)
        val mediaRepo = MediaStoreRepository(app.contentResolver)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val prefs = SyncPreferencesStore.getInstance(app)
        val dummyGateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String, contentUri: android.net.Uri, fileName: String,
                mimeType: String, sizeBytes: Long, onProgress: (Long, Long) -> Unit
            ) = UploadResult("t", "s")
            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("a", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String, albumId: String?, items: List<BatchUploadItem>
            ) = emptyList<BatchCreateOutcome>()
        }
        val coordinator = SyncRunCoordinator(app, authManager, db.syncItemDao(), db.folderAlbumDao(), dummyGateway, progressBus)

        assertTrue(progressBus.tryAcquire())
        val worker = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setRunAttemptCount(0)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AutoBackupWorker(appContext, workerParameters, authManager, db.syncItemDao(), prefs, cacheRepo, coordinator, progressBus)
            })
            .build()

        val result = worker.doWork()
        assertEquals(ListenableWorker.Result.retry(), result)

        val exhaustedWorker = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setRunAttemptCount(3)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AutoBackupWorker(appContext, workerParameters, authManager, db.syncItemDao(), prefs, cacheRepo, coordinator, progressBus)
            })
            .build()
        assertEquals(ListenableWorker.Result.failure(), exhaustedWorker.doWork())
        authManager.dispose()
    }

    @Test
    fun releasesLockWhenQueueIsEmptyAndRunsCoordinatorCleanlyWhenNonEmpty() = runTest {
        Shadows.shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO
        )
        val store = InMemoryAuthStore()
        val serviceConfig = AuthorizationServiceConfiguration(
            android.net.Uri.parse("https://accounts.google.com/o/oauth2/v2/auth"),
            android.net.Uri.parse("https://oauth2.googleapis.com/token")
        )
        val req = AuthorizationRequest.Builder(
            serviceConfig, "123-abc.apps.googleusercontent.com",
            ResponseTypeValues.CODE, android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")
        ).build()
        val resp = AuthorizationResponse.Builder(req).setAuthorizationCode("c").build()
        val state = AuthState(resp, null)
        val tok = TokenResponse.Builder(
            TokenRequest.Builder(serviceConfig, "123-abc.apps.googleusercontent.com")
                .setGrantType("authorization_code").setAuthorizationCode("c")
                .setRedirectUri(android.net.Uri.parse("com.googleusercontent.apps.123-abc:/oauth2redirect")).build()
        ).setAccessToken("at").setAccessTokenExpirationTime(System.currentTimeMillis() + 60_000L).build()
        state.update(tok, null)
        store.saveAuthState(state)

        val authManager = GoogleAuthManager(app, store, OkHttpClient())
        val db = SyncDatabase.getInstance(app)
        db.syncItemDao().clearAll()
        val mediaRepo = MediaStoreRepository(app.contentResolver)
        val cacheRepo = MediaCacheRepository(mediaRepo)
        val prefs = SyncPreferencesStore.getInstance(app)
        val dummyGateway = object : PhotosRemoteGateway {
            override suspend fun uploadResumable(
                accessToken: String, contentUri: android.net.Uri, fileName: String,
                mimeType: String, sizeBytes: Long, onProgress: (Long, Long) -> Unit
            ) = UploadResult("t", "s")
            override suspend fun listAppAlbums(accessToken: String) = emptyList<RemoteAlbumInfo>()
            override suspend fun createAlbum(accessToken: String, title: String) = RemoteAlbumInfo("a", title)
            override suspend fun batchCreateMediaItems(
                accessToken: String, albumId: String?, items: List<BatchUploadItem>
            ) = items.map { BatchCreateOutcome(it.uploadToken, true, "remote-${it.fileName}", null) }
        }
        val coordinator = SyncRunCoordinator(app, authManager, db.syncItemDao(), db.folderAlbumDao(), dummyGateway, progressBus)

        val emptyWorker = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AutoBackupWorker(appContext, workerParameters, authManager, db.syncItemDao(), prefs, cacheRepo, coordinator, progressBus)
            })
            .build()

        assertEquals(ListenableWorker.Result.success(), emptyWorker.doWork())
        assertFalse(progressBus.isSyncActive())

        val cursor = RoboCursor().apply {
            setColumnNames(
                listOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.SIZE,
                    "datetaken",
                    MediaStore.MediaColumns.DATE_MODIFIED
                )
            )
            setResults(
                arrayOf(
                    arrayOf(42L, "IMG_42.jpg", "Camera", "image/jpeg", 1024L, 1_700_000_000_000L, 1_700_000_000L)
                )
            )
        }
        Shadows.shadowOf(app.contentResolver).setCursor(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cursor)

        val nonEmptyWorker = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ) = AutoBackupWorker(appContext, workerParameters, authManager, db.syncItemDao(), prefs, cacheRepo, coordinator, progressBus)
            })
            .build()

        assertEquals(ListenableWorker.Result.success(), nonEmptyWorker.doWork())
        assertFalse(progressBus.isSyncActive())
        authManager.dispose()
    }

    @Test
    fun photoSyncAppWorkerFactoryCreatesAutoBackupWorkerAndDisablesDefaultWorkManagerInitializer() {
        val photoSyncApp = app as PhotoSyncApp
        var directCreated: ListenableWorker? = null
        val built = TestListenableWorkerBuilder<AutoBackupWorker>(app)
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(
                    appContext: android.content.Context,
                    workerClassName: String,
                    workerParameters: WorkerParameters
                ): ListenableWorker? {
                    return photoSyncApp.workManagerConfiguration.workerFactory
                        .createWorker(appContext, AutoBackupWorker::class.java.name, workerParameters)
                        .also { directCreated = it }
                }
            })
            .build()

        assertTrue(directCreated is AutoBackupWorker)
        assertEquals(AutoBackupWorker::class.java, built.javaClass)

        @Suppress("DEPRECATION")
        val providers = app.packageManager.getPackageInfo(
            app.packageName,
            PackageManager.GET_PROVIDERS or PackageManager.GET_META_DATA
        ).providers.orEmpty()
        val startupProvider = providers.firstOrNull {
            it.name == "androidx.startup.InitializationProvider"
        }
        assertNotNull("InitializationProvider must be present in merged manifest", startupProvider)
        assertFalse(
            "androidx.work.WorkManagerInitializer must be removed via tools:node=\"remove\"",
            startupProvider?.metaData?.containsKey("androidx.work.WorkManagerInitializer") == true
        )
    }
}
