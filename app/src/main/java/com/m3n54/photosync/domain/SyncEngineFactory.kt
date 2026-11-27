package com.m3n54.photosync.domain

import android.content.Context
import com.m3n54.photosync.auth.EncryptedAuthStore
import com.m3n54.photosync.auth.GoogleAuthManager
import com.m3n54.photosync.data.local.SyncDatabase
import com.m3n54.photosync.data.remote.PhotosApiClient
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

object SyncEngineFactory {

    fun create(context: Context): SyncEngine {
        val appContext = context.applicationContext
        val db = SyncDatabase.getInstance(appContext)
        val authManager = GoogleAuthManager(appContext, EncryptedAuthStore(appContext))
        val okHttp = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .build()
        val apiClient = PhotosApiClient(okHttp, appContext.contentResolver)
        val resolver = AlbumResolver(db.folderAlbumDao(), apiClient)
        return SyncEngine(
            tokenProvider = { block -> authManager.withFreshAccessToken(block) },
            syncItemDao = db.syncItemDao(),
            albumResolver = resolver,
            apiClient = apiClient
        )
    }
}
