package com.example.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "downloaded_music")
data class DownloadedMusicEntity(
    @PrimaryKey val trackId: String,
    val title: String,
    val artist: String,
    val durationSec: Int = 0,
    val artworkUrl: String = "",
    val streamUrl: String = "",
    val localFilePath: String,
    val sourceProvider: String = PROVIDER_AUDIUS,
    val fileSizeBytes: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val lastPlayedAt: Long = 0L
) {
    companion object {
        const val PROVIDER_AUDIUS = "AUDIUS"
        const val PROVIDER_ARCHIVE = "ARCHIVE"
        const val PROVIDER_LOCAL_IMPORT = "LOCAL_IMPORT"
        const val PROVIDER_CUSTOM = "CUSTOM"
    }
}
