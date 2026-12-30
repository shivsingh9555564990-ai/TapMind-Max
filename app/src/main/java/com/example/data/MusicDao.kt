package com.example.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface MusicDao {
    @Query("SELECT * FROM downloaded_music ORDER BY lastPlayedAt DESC, createdAt DESC")
    fun observeAllTracks(): Flow<List<DownloadedMusicEntity>>

    @Query("SELECT * FROM downloaded_music ORDER BY lastPlayedAt DESC, createdAt DESC")
    suspend fun getAllTracksList(): List<DownloadedMusicEntity>

    @Query("SELECT * FROM downloaded_music WHERE trackId = :trackId LIMIT 1")
    suspend fun getTrackById(trackId: String): DownloadedMusicEntity?

    @Query(
        "SELECT * FROM downloaded_music " +
            "WHERE title LIKE '%' || :query || '%' OR artist LIKE '%' || :query || '%' " +
            "ORDER BY lastPlayedAt DESC, createdAt DESC"
    )
    suspend fun searchOfflineTracks(query: String): List<DownloadedMusicEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertTrack(track: DownloadedMusicEntity)

    @Query("UPDATE downloaded_music SET lastPlayedAt = :timestamp WHERE trackId = :trackId")
    suspend fun updateLastPlayed(trackId: String, timestamp: Long)

    @Query("DELETE FROM downloaded_music WHERE trackId = :trackId")
    suspend fun deleteTrackById(trackId: String)
}
