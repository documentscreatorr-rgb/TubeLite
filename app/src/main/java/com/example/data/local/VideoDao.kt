package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface VideoDao {

    @Query("SELECT * FROM saved_videos WHERE isHistory = 1 ORDER BY lastWatchedAt DESC")
    fun observeHistory(): Flow<List<VideoEntity>>

    @Query("SELECT * FROM saved_videos WHERE isWatchLater = 1 ORDER BY watchLaterAt DESC")
    fun observeWatchLater(): Flow<List<VideoEntity>>

    @Query("SELECT * FROM saved_videos WHERE isBookmark = 1 ORDER BY bookmarkedAt DESC")
    fun observeBookmarks(): Flow<List<VideoEntity>>

    @Query("SELECT * FROM saved_videos WHERE isDownload = 1 ORDER BY downloadAt DESC")
    fun observeDownloads(): Flow<List<VideoEntity>>

    @Query("SELECT * FROM saved_videos WHERE isDownload = 1")
    suspend fun getAllDownloads(): List<VideoEntity>

    @Query("SELECT * FROM saved_videos WHERE videoId = :videoId LIMIT 1")
    suspend fun getById(videoId: String): VideoEntity?

    @Query("SELECT * FROM saved_videos WHERE videoId = :videoId LIMIT 1")
    fun observeById(videoId: String): Flow<VideoEntity?>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(video: VideoEntity)

    @Query("UPDATE saved_videos SET isHistory = 0, lastWatchedAt = 0")
    suspend fun clearHistoryFlags()

    @Query("UPDATE saved_videos SET isWatchLater = 0, watchLaterAt = 0")
    suspend fun clearWatchLaterFlags()

    @Query("UPDATE saved_videos SET isBookmark = 0, bookmarkedAt = 0")
    suspend fun clearBookmarkFlags()

    @Query(
        "UPDATE saved_videos SET isDownload = 0, downloadAt = 0, downloadQuality = '', " +
            "downloadStatus = 'NONE', downloadProgress = 0, downloadedBytes = 0, " +
            "totalBytes = 0, localFilePath = '', downloadError = ''"
    )
    suspend fun clearDownloadFlags()

    @Query(
        "UPDATE saved_videos SET downloadStatus = :status, downloadProgress = :progress, " +
            "downloadedBytes = :downloadedBytes, totalBytes = :totalBytes, downloadError = '' " +
            "WHERE videoId = :videoId"
    )
    suspend fun updateDownloadProgress(
        videoId: String,
        status: String,
        progress: Int,
        downloadedBytes: Long,
        totalBytes: Long
    )

    @Query(
        "UPDATE saved_videos SET downloadStatus = 'COMPLETED', downloadProgress = 100, " +
            "downloadedBytes = :fileBytes, totalBytes = :fileBytes, localFilePath = :localFilePath, " +
            "downloadError = '' WHERE videoId = :videoId"
    )
    suspend fun updateDownloadCompleted(
        videoId: String,
        fileBytes: Long,
        localFilePath: String
    )

    @Query(
        "UPDATE saved_videos SET downloadStatus = :status, downloadError = :error WHERE videoId = :videoId"
    )
    suspend fun updateDownloadState(
        videoId: String,
        status: String,
        error: String = ""
    )

    @Query(
        "UPDATE saved_videos SET lastPositionSec = :positionSec, durationSec = :durationSec, lastWatchedAt = :updatedAt WHERE videoId = :videoId"
    )
    suspend fun updatePlaybackProgress(
        videoId: String,
        positionSec: Int,
        durationSec: Int,
        updatedAt: Long
    )

    @Query("DELETE FROM saved_videos WHERE isHistory = 0 AND isBookmark = 0 AND isWatchLater = 0 AND isDownload = 0")
    suspend fun purgeOrphanedEntries()
}
