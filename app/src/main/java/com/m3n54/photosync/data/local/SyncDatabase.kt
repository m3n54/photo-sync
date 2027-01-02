package com.m3n54.photosync.data.local

import android.annotation.SuppressLint
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

class SyncConverters {
    @TypeConverter
    fun fromStatus(status: SyncStatus): String = status.name

    @TypeConverter
    fun toStatus(value: String): SyncStatus =
        SyncStatus.entries.firstOrNull { it.name == value } ?: SyncStatus.PENDING
}

@Database(
    entities = [SyncedItemEntity::class, FolderAlbumEntity::class],
    version = 2,
    exportSchema = true
)
@TypeConverters(SyncConverters::class)
abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncItemDao(): SyncItemDao
    abstract fun folderAlbumDao(): FolderAlbumDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `synced_items` ADD COLUMN `contentSha256` TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_synced_items_status` ON `synced_items` (`status`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_synced_items_fingerprint` ON `synced_items` (`fingerprint`)")
            }
        }

        @Volatile
        private var INSTANCE: SyncDatabase? = null

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private var INSTANCE_APP: Context? = null

        fun getInstance(context: Context): SyncDatabase {
            val app = context.applicationContext
            val existing = INSTANCE
            if (existing != null && INSTANCE_APP === app) {
                return existing
            }
            return synchronized(this) {
                val lockedExisting = INSTANCE
                if (lockedExisting != null && INSTANCE_APP === app) {
                    lockedExisting
                } else {
                    runCatching { lockedExisting?.close() }
                    Room.databaseBuilder(
                        app,
                        SyncDatabase::class.java,
                        "photo_sync.db"
                    )
                        .addMigrations(MIGRATION_1_2)
                        .build()
                        .also {
                            INSTANCE_APP = app
                            INSTANCE = it
                        }
                }
            }
        }
    }
}
