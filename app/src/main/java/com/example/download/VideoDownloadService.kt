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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class VideoDownloadService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val concurrencySemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)
    private lateinit var downloadManager: VideoDownloadManager
    private lateinit var notificationManager: NotificationManager

    @Volatile
    private var latestStartId: Int = 0

    override fun onCreate() {
        super.onCreate()
        downloadManager = (application as TubeLiteApp).downloadManager
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_START_DOWNLOAD -> {
                val videoId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
                val url = intent.getStringExtra(EXTRA_URL).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
                val channelName = intent.getStringExtra(EXTRA_CHANNEL).orEmpty()
                val quality = intent.getStringExtra(EXTRA_QUALITY).orEmpty()
                if (videoId.isBlank() || url.isBlank()) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }

                promoteToForeground(
                    title = title.ifBlank { getString(R.string.default_video_title) },
                    progress = 0,
                    downloadedBytes = 0L,
                    totalBytes = 0L,
                    indeterminate = true
                )

                var generation = 0L
                val job = serviceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    concurrencySemaphore.withPermit {
                        val result = downloadManager.executeDownloadTask(
                            videoId = videoId,
                            url = url,
                            initialTitle = title,
                            initialChannel = channelName,
                            quality = quality,
                            generation = generation,
                            onNotificationProgress = { curTitle, progress, done, total, indet ->
                                promoteToForeground(
                                    title = curTitle,
                                    progress = progress,
                                    downloadedBytes = done,
                                    totalBytes = total,
                                    indeterminate = indet
                                )
                            }
                        )
                        if (result.isSuccess) {
                            postCompletedNotification(
                                videoId,
                                title.ifBlank { getString(R.string.default_video_title) },
                                quality
                            )
                        }
                    }
                }
                generation = downloadManager.registerJob(videoId, job)
                job.invokeOnCompletion {
                    downloadManager.unregisterJob(videoId, job)
                    stopIfIdle()
                }
                job.start()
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
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopIfIdle() {
        if (downloadManager.activeDownloadCount() == 0) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                FOREGROUND_NOTIF_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(FOREGROUND_NOTIF_ID, notification)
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
        private const val MAX_CONCURRENT_DOWNLOADS = 2

        private const val ACTION_START_DOWNLOAD = "com.example.tubelite.ACTION_START_DOWNLOAD"
        private const val ACTION_PAUSE_ALL = "com.example.tubelite.ACTION_PAUSE_ALL"
        private const val EXTRA_VIDEO_ID = "extra_video_id"
        private const val EXTRA_URL = "extra_url"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_CHANNEL = "extra_channel"
        private const val EXTRA_QUALITY = "extra_quality"

        fun startDownload(
            context: Context,
            videoId: String,
            url: String,
            title: String,
            channelName: String,
            quality: String
        ) {
            val intent = Intent(context, VideoDownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_VIDEO_ID, videoId)
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_CHANNEL, channelName)
                putExtra(EXTRA_QUALITY, quality)
            }
            ContextCompat.startForegroundService(context, intent)
        }
    }
}
