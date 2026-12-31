package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.io.File

@Entity(tableName = "saved_videos")
data class VideoEntity(
    @PrimaryKey
    val videoId: String,
    val url: String,
    val title: String,
    val channelName: String,
    val thumbnailUrl: String,
    val lastWatchedAt: Long = 0L,
    val bookmarkedAt: Long = 0L,
    val watchLaterAt: Long = 0L,
    val isHistory: Boolean = false,
    val isBookmark: Boolean = false,
    val isWatchLater: Boolean = false,
    val lastPositionSec: Int = 0,
    val durationSec: Int = 0,
    val isDownload: Boolean = false,
    val downloadAt: Long = 0L,
    val downloadQuality: String = "",
    val downloadStatus: String = DOWNLOAD_STATUS_NONE,
    val downloadProgress: Int = 0,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val localFilePath: String = "",
    val downloadError: String = ""
) {
    fun hasIncompleteProgress(): Boolean {
        if (lastPositionSec < MIN_RESUME_SECONDS) return false
        return durationSec <= 0 || lastPositionSec < durationSec - END_BUFFER_SECONDS
    }

    fun progressPercent(): Int {
        if (!hasIncompleteProgress() || durationSec <= 0) return 0
        return ((lastPositionSec.toLong() * 100L) / durationSec.toLong()).toInt().coerceIn(2, 98)
    }

    fun isActivelyDownloading(): Boolean {
        return isDownload && (
            downloadStatus == DOWNLOAD_STATUS_QUEUED ||
                downloadStatus == DOWNLOAD_STATUS_DOWNLOADING ||
                downloadStatus == DOWNLOAD_STATUS_MUXING
            )
    }

    fun hasPlayableOfflineFile(): Boolean {
        if (!isDownload || downloadStatus != DOWNLOAD_STATUS_COMPLETED || localFilePath.isBlank()) {
            return false
        }
        val file = File(localFilePath)
        return file.exists() && file.length() > 1024L
    }

    companion object {
        const val MIN_RESUME_SECONDS = 5
        const val END_BUFFER_SECONDS = 10

        const val DOWNLOAD_STATUS_NONE = "NONE"
        const val DOWNLOAD_STATUS_QUEUED = "QUEUED"
        const val DOWNLOAD_STATUS_DOWNLOADING = "DOWNLOADING"
        const val DOWNLOAD_STATUS_MUXING = "MUXING"
        const val DOWNLOAD_STATUS_PAUSED = "PAUSED"
        const val DOWNLOAD_STATUS_COMPLETED = "COMPLETED"
        const val DOWNLOAD_STATUS_FAILED = "FAILED"
    }
}
