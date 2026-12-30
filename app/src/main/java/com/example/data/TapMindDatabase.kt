package com.example.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ChatSessionEntity::class,
        ChatMessageEntity::class,
        AgentStepLogEntity::class,
        AgentCheckpointEntity::class,
        NormalMemoryEntity::class,
        LectureNoteEntity::class,
        DownloadedMusicEntity::class
    ],
    version = 6,
    exportSchema = false
)
abstract class TapMindDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao
    abstract fun musicDao(): MusicDao

    companion object {
        @Volatile
        private var INSTANCE: TapMindDatabase? = null

        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `downloaded_music` (
                        `trackId` TEXT NOT NULL,
                        `title` TEXT NOT NULL,
                        `artist` TEXT NOT NULL,
                        `durationSec` INTEGER NOT NULL DEFAULT 0,
                        `artworkUrl` TEXT NOT NULL DEFAULT '',
                        `streamUrl` TEXT NOT NULL DEFAULT '',
                        `localFilePath` TEXT NOT NULL,
                        `sourceProvider` TEXT NOT NULL DEFAULT 'AUDIUS',
                        `fileSizeBytes` INTEGER NOT NULL DEFAULT 0,
                        `createdAt` INTEGER NOT NULL DEFAULT 0,
                        `lastPlayedAt` INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY(`trackId`)
                    )
                    """.trimIndent()
                )
            }
        }

        fun getInstance(context: Context): TapMindDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    TapMindDatabase::class.java,
                    "tapmind_local.db"
                )
                    .addMigrations(MIGRATION_5_6)
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
