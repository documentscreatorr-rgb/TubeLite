package com.example.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.TubeLiteApp
import com.example.ui.player.OfflinePlayerActivity

class VideoDownloadService : Service(), VideoDownloadManager.ServiceListener {

    private lateinit var downloadManager: VideoDownloadManager
    private lateinit var notificationManager: NotificationManager

    @Volatile
    private var latestStartId: Int = 0

    override fun onCreate() {
        super.onCreate()
        downloadManager = (application as TubeLiteApp).downloadManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
        downloadManager.registerServiceListener(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_ENSURE_FOREGROUND -> {
                val title = intent.getStringExtra(EXTRA_TITLE)
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.default_video_title)
                promoteToForeground(
                    title = title,
                    progress = 0,
                    downloadedBytes = 0L,
                    totalBytes = 0L,
                    indeterminate = true
                )
                if (downloadManager.activeDownloadCount() == 0) {
                    stopIfIdle()
                }
            }

            ACTION_PAUSE_ALL -> {
                downloadManager.pauseAllActiveFromTimeout()
                stopIfIdle()
            }

            else -> {
                stopIfIdle()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        downloadManager.pauseAllActiveFromTimeout()
        stopSelfResult(startId)
    }

    override fun onDestroy() {
        if (::downloadManager.isInitialized) {
            downloadManager.unregisterServiceListener(this)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDownloadNotificationProgress(
        title: String,
        progress: Int,
        downloadedBytes: Long,
        totalBytes: Long,
        indeterminate: Boolean
    ) {
        promoteToForeground(
            title = title,
            progress = progress,
            downloadedBytes = downloadedBytes,
            totalBytes = totalBytes,
            indeterminate = indeterminate
        )
    }

    override fun onDownloadTaskCompleted(videoId: String, title: String, quality: String) {
        postCompletedNotification(
            videoId = videoId,
            title = title.ifBlank { getString(R.string.default_video_title) },
            quality = quality
        )
    }

    override fun onAllDownloadsIdle() {
        stopIfIdle()
    }

    private fun stopIfIdle() {
        if (!::downloadManager.isInitialized || downloadManager.activeDownloadCount() == 0) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
            }
            stopSelfResult(latestStartId)
        }
    }

    private fun promoteToForeground(
        title: String,
        progress: Int,
        downloadedBytes: Long,
        totalBytes: Long,
        indeterminate: Boolean
    ) {
        val openAppIntent = PendingIntent.getActivity(
            this,
            2001,
            Intent(this, MainActivity::class.java).apply {
                putExtra(EXTRA_OPEN_DOWNLOADS_TAB, true)
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = PendingIntent.getService(
            this,
            2002,
            Intent(this, VideoDownloadService::class.java).setAction(ACTION_PAUSE_ALL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val statusText = when {
            indeterminate -> getString(R.string.download_notif_preparing)
            totalBytes > 0L -> getString(
                R.string.download_notif_progress_size,
                progress,
                VideoDownloadManager.formatBytes(downloadedBytes),
                VideoDownloadManager.formatBytes(totalBytes)
            )
            else -> getString(R.string.download_notif_progress_pct, progress)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(statusText)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, progress.coerceIn(0, 100), indeterminate)
            .setContentIntent(openAppIntent)
            .addAction(0, getString(R.string.action_pause), pauseIntent)
            .build()

        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    FOREGROUND_NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(FOREGROUND_NOTIF_ID, notification)
            }
        }.isSuccess
        if (!promoted) {
            runCatching { notificationManager.notify(FOREGROUND_NOTIF_ID, notification) }
        }
    }

    private fun postCompletedNotification(videoId: String, title: String, quality: String) {
        val playIntent = OfflinePlayerActivity.createIntent(this, videoId).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentIntent = PendingIntent.getActivity(
            this,
            videoId.hashCode(),
            playIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(title)
            .setContentText(getString(R.string.download_notif_complete, quality))
            .setAutoCancel(true)
            .setContentIntent(contentIntent)
            .build()
        runCatching {
            notificationManager.notify(COMPLETED_NOTIF_BASE + (videoId.hashCode() and 0x0FFF), notification)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.download_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.download_channel_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val EXTRA_OPEN_DOWNLOADS_TAB = "extra_open_downloads_tab"

        private const val CHANNEL_ID = "tubelite_downloads"
        private const val FOREGROUND_NOTIF_ID = 4101
        private const val COMPLETED_NOTIF_BASE = 5000

        private const val ACTION_ENSURE_FOREGROUND = "com.example.tubelite.ACTION_ENSURE_FOREGROUND"
        private const val ACTION_PAUSE_ALL = "com.example.tubelite.ACTION_PAUSE_ALL"
        private const val EXTRA_TITLE = "extra_title"

        fun ensureServiceRunning(context: Context, title: String) {
            val intent = Intent(context, VideoDownloadService::class.java).apply {
                action = ACTION_ENSURE_FOREGROUND
                putExtra(EXTRA_TITLE, title)
            }
            // Fall back silently if Android blocks FGS start; VideoDownloadManager still completes in-process.
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
