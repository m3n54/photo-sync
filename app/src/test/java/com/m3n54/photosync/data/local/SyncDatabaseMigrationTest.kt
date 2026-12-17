package com.m3n54.photosync.data.local

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncDatabaseMigrationTest {

    @Test
    fun migratesV1ToV2PreservingExistingRowsAndAddingIndices() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_${System.nanoTime()}.db"

        val v1Callback = object : SupportSQLiteOpenHelper.Callback(1) {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `synced_items` (
                        `mediaStoreId` INTEGER NOT NULL,
                        `fingerprint` TEXT NOT NULL,
                        `bucketName` TEXT NOT NULL,
                        `mimeType` TEXT NOT NULL,
                        `sizeBytes` INTEGER NOT NULL,
                        `status` TEXT NOT NULL,
                        `googleMediaItemId` TEXT,
                        `googleAlbumId` TEXT,
                        `errorMessage` TEXT,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`mediaStoreId`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `folder_album_map` (
                        `bucketName` TEXT NOT NULL,
                        `googleAlbumId` TEXT NOT NULL,
                        `albumTitle` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`bucketName`)
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO `synced_items`
                    VALUES (42, 'IMG_42.jpg_1024_100', 'Camera', 'image/jpeg', 1024, 'SYNCED', 'g42', 'alb1', NULL, 555)
                    """.trimIndent()
                )
                db.execSQL(
                    "INSERT INTO `folder_album_map` VALUES ('Camera', 'alb1', 'Camera', 555)"
                )
            }

            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }

        val v1Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbName)
                .callback(v1Callback)
                .build()
        )
        v1Helper.writableDatabase.close()
        v1Helper.close()

        val migratedDb = Room.databaseBuilder(context, SyncDatabase::class.java, dbName)
            .addMigrations(SyncDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val items = migratedDb.syncItemDao().getAll()
            assertEquals(1, items.size)
            assertEquals(42L, items.first().mediaStoreId)
            assertEquals(SyncStatus.SYNCED, items.first().status)
            assertNull(items.first().contentSha256)
            assertEquals("alb1", migratedDb.folderAlbumDao().getByBucket("Camera")?.googleAlbumId)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
