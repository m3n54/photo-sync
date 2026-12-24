package com.m3n54.photosync.data.media

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
class MediaCacheRepositoryTest {

    @Test
    fun cancellingLeaderCallerDoesNotCancelConcurrentWaiter() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val queryStarted = CountDownLatch(1)
        val allowQueryFinish = CountDownLatch(1)
        val imageQueryCount = AtomicInteger(0)

        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): Cursor {
                val cols = arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
                    MediaStore.MediaColumns.MIME_TYPE,
                    MediaStore.MediaColumns.SIZE,
                    "datetaken",
                    MediaStore.MediaColumns.DATE_MODIFIED
                )
                val cursor = MatrixCursor(cols)
                if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                    imageQueryCount.incrementAndGet()
                    queryStarted.countDown()
                    allowQueryFinish.await(5, TimeUnit.SECONDS)
                    cursor.addRow(arrayOf(77L, "photo.jpg", "Camera", "image/jpeg", 2048L, 1_700_000_000_000L, 1_700_000_000L))
                }
                return cursor
            }

            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
        }
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)

        val mediaRepo = MediaStoreRepository(app.contentResolver, ioDispatcher = Dispatchers.IO)
        val cacheRepo = MediaCacheRepository(mediaRepo, ioDispatcher = Dispatchers.IO)

        val leaderJob = launch(Dispatchers.IO) {
            cacheRepo.refresh(force = true)
        }
        assertEquals(true, queryStarted.await(5, TimeUnit.SECONDS))

        val waiterStarted = CompletableDeferred<Unit>()
        val waiterDeferred = async(Dispatchers.IO) {
            waiterStarted.complete(Unit)
            cacheRepo.refresh(force = true)
        }
        waiterStarted.await()

        // Cancel leader while scan is still running; waiter must NOT receive CancellationException.
        leaderJob.cancel()
        leaderJob.join()

        allowQueryFinish.countDown()
        val result = withTimeout(5_000L) { waiterDeferred.await() }
        assertEquals(listOf(77L), result.map { it.mediaStoreId })
        assertEquals(1, imageQueryCount.get())
    }
}
