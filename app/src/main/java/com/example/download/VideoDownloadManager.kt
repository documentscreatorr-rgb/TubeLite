package com.example.download

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.example.data.local.VideoEntity
import com.example.data.repository.LibraryRepository
import com.example.web.YoutubeUrlHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.isActive

class VideoDownloadManager(
    context: Context,
    private val repository: LibraryRepository
) {
    private val appContext = context.applicationContext
    private val httpClient: OkHttpClient = YoutubeStreamExtractor.defaultHttpClient()
    private val extractor = YoutubeStreamExtractor(httpClient)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val pausedByUser = ConcurrentHashMap.newKeySet<String>()
    private val cancelledByUser = ConcurrentHashMap.newKeySet<String>()

    val offlineVideosDir: File by lazy {
        File(appContext.filesDir, "offline_videos").apply { mkdirs() }
    }

    val tempPartsDir: File by lazy {
        File(appContext.cacheDir, "download_parts").apply { mkdirs() }
    }

    init {
        // Recover any stale "DOWNLOADING/QUEUED/MUXING" rows from a prior killed process
        scope.launch {
            runCatching {
                repository.getAllDownloads().forEach { item ->
                    if (item.isActivelyDownloading()) {
                        repository.updateDownloadState(
                            item.videoId,
                            VideoEntity.DOWNLOAD_STATUS_PAUSED,
                            ""
                        )
                    }
                }
            }
        }
    }

    suspend fun probeQualityEstimates(videoId: String): Map<String, QualityEstimate> {
        return withContext(Dispatchers.IO) {
            extractor.probeQualityEstimates(videoId)
        }
    }

    fun enqueueDownload(
        url: String,
        title: String,
        channelName: String,
        quality: String
    ) {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        val normalizedUrl = YoutubeUrlHelper.buildWatchUrl(videoId)
        val cleanQuality = quality.ifBlank { repository.getPreferredDownloadQuality() }
        pausedByUser.remove(videoId)
        cancelledByUser.remove(videoId)

        scope.launch {
            repository.addToDownloads(
                url = normalizedUrl,
                title = title,
                channelName = channelName,
                quality = cleanQuality,
                status = VideoEntity.DOWNLOAD_STATUS_QUEUED
            )
            VideoDownloadService.startDownload(
                context = appContext,
                videoId = videoId,
                url = normalizedUrl,
                title = title,
                channelName = channelName,
                quality = cleanQuality
            )
        }
    }

    fun pauseDownload(videoId: String) {
        pausedByUser.add(videoId)
        activeJobs[videoId]?.cancel()
        scope.launch {
            repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_PAUSED, "")
        }
    }

    fun cancelDownload(videoId: String) {
        cancelledByUser.add(videoId)
        pausedByUser.remove(videoId)
        activeJobs[videoId]?.cancel()
        scope.launch {
            cleanupTempFiles(videoId)
            repository.removeFromTab(videoId, com.example.data.repository.LibraryTab.DOWNLOADS)
        }
    }

    fun resumeOrRetryDownload(item: VideoEntity) {
        enqueueDownload(
            url = item.url,
            title = item.title,
            channelName = item.channelName,
            quality = item.downloadQuality.ifBlank { repository.getPreferredDownloadQuality() }
        )
    }

    fun pauseAllActiveFromTimeout() {
        val ids = activeJobs.keys().toList()
        ids.forEach { pauseDownload(it) }
    }

    fun clearAllLocalFiles() {
        val ids = activeJobs.keys().toList()
        ids.forEach { id ->
            cancelledByUser.add(id)
            activeJobs[id]?.cancel()
        }
        runCatching {
            offlineVideosDir.listFiles()?.forEach { it.delete() }
            tempPartsDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun isDownloading(videoId: String): Boolean = activeJobs.containsKey(videoId)

    fun activeDownloadCount(): Int = activeJobs.size

    fun registerJob(videoId: String, job: Job) {
        activeJobs[videoId]?.cancel()
        activeJobs[videoId] = job
    }

    fun unregisterJob(videoId: String, job: Job) {
        activeJobs.remove(videoId, job)
    }

    suspend fun executeDownloadTask(
        videoId: String,
        url: String,
        initialTitle: String,
        initialChannel: String,
        quality: String,
        onNotificationProgress: (title: String, progress: Int, downloadedBytes: Long, totalBytes: Long, indeterminate: Boolean) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        pausedByUser.remove(videoId)
        cancelledByUser.remove(videoId)

        var displayTitle = initialTitle.ifBlank { "YouTube Video" }
        try {
            val extracted = extractor.extractStreamPlan(videoId, quality)
            if (extracted.title.isNotBlank()) {
                displayTitle = extracted.title
            }
            repository.updateDownloadMetadata(
                videoId = videoId,
                title = displayTitle,
                channelName = extracted.channelName.ifBlank { initialChannel },
                durationSec = extracted.durationSec
            )

            onNotificationProgress(displayTitle, 0, 0L, 0L, true)
            repository.updateDownloadProgress(
                videoId = videoId,
                status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                progress = 0,
                downloadedBytes = 0L,
                totalBytes = 0L
            )

            val outputFile = when (val plan = extracted.plan) {
                is DownloadPlan.MuxedStream -> {
                    val targetFile = File(offlineVideosDir, "video_$videoId.mp4")
                    val partFile = File(tempPartsDir, "${videoId}_muxed.mp4.part")
                    val total = plan.contentLength.coerceAtLeast(0L)
                    downloadFileResumable(
                        url = plan.url,
                        userAgent = extracted.userAgent,
                        destFile = partFile,
                        knownTotalBytes = total,
                        onBytesProgress = { done, totalBytes ->
                            val pct = if (totalBytes > 0L) ((done * 100L) / totalBytes).toInt().coerceIn(0, 99) else 0
                            onNotificationProgress(displayTitle, pct, done, totalBytes, totalBytes <= 0L)
                            repository.updateDownloadProgress(
                                videoId = videoId,
                                status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                                progress = pct,
                                downloadedBytes = done,
                                totalBytes = totalBytes
                            )
                        }
                    )
                    if (targetFile.exists()) targetFile.delete()
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }
                    targetFile
                }

                is DownloadPlan.AdaptiveSplit -> {
                    val ext = if (plan.isWebm) "webm" else "mp4"
                    val targetFile = File(offlineVideosDir, "video_$videoId.$ext")
                    val videoPart = File(tempPartsDir, "${videoId}_video.$ext.part")
                    val audioPart = File(tempPartsDir, "${videoId}_audio.$ext.part")

                    val estTotal = (plan.videoBytes + plan.audioBytes).coerceAtLeast(0L)
                    var videoDone = videoPart.takeIf { it.exists() }?.length() ?: 0L
                    var audioDone = audioPart.takeIf { it.exists() }?.length() ?: 0L

                    downloadFileResumable(
                        url = plan.videoUrl,
                        userAgent = extracted.userAgent,
                        destFile = videoPart,
                        knownTotalBytes = plan.videoBytes,
                        onBytesProgress = { done, actualVideoTotal ->
                            videoDone = done
                            val combinedTotal = (actualVideoTotal + plan.audioBytes).coerceAtLeast(estTotal)
                            val combinedDone = videoDone + audioDone
                            val pct = if (combinedTotal > 0L) {
                                ((combinedDone * 94L) / combinedTotal).toInt().coerceIn(0, 94)
                            } else 0
                            onNotificationProgress(displayTitle, pct, combinedDone, combinedTotal, combinedTotal <= 0L)
                            repository.updateDownloadProgress(
                                videoId = videoId,
                                status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                                progress = pct,
                                downloadedBytes = combinedDone,
                                totalBytes = combinedTotal
                            )
                        }
                    )

                    downloadFileResumable(
                        url = plan.audioUrl,
                        userAgent = extracted.userAgent,
                        destFile = audioPart,
                        knownTotalBytes = plan.audioBytes,
                        onBytesProgress = { done, actualAudioTotal ->
                            audioDone = done
                            val finalVideoTotal = videoPart.length().coerceAtLeast(plan.videoBytes)
                            val combinedTotal = (finalVideoTotal + actualAudioTotal).coerceAtLeast(estTotal)
                            val combinedDone = finalVideoTotal + audioDone
                            val pct = if (combinedTotal > 0L) {
                                ((combinedDone * 94L) / combinedTotal).toInt().coerceIn(0, 94)
                            } else 85
                            onNotificationProgress(displayTitle, pct, combinedDone, combinedTotal, false)
                            repository.updateDownloadProgress(
                                videoId = videoId,
                                status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                                progress = pct,
                                downloadedBytes = combinedDone,
                                totalBytes = combinedTotal
                            )
                        }
                    )

                    val totalMergedSize = videoPart.length() + audioPart.length()
                    onNotificationProgress(displayTitle, 96, totalMergedSize, totalMergedSize, true)
                    repository.updateDownloadProgress(
                        videoId = videoId,
                        status = VideoEntity.DOWNLOAD_STATUS_MUXING,
                        progress = 96,
                        downloadedBytes = totalMergedSize,
                        totalBytes = totalMergedSize
                    )

                    Mp4StreamMuxer.muxVideoAndAudio(
                        videoFile = videoPart,
                        audioFile = audioPart,
                        outputFile = targetFile,
                        isWebm = plan.isWebm,
                        shouldContinue = {
                            coroutineContext.isActive &&
                                !pausedByUser.contains(videoId) &&
                                !cancelledByUser.contains(videoId)
                        }
                    )
                    videoPart.delete()
                    audioPart.delete()
                    targetFile
                }

                is DownloadPlan.HlsStream -> {
                    val targetFile = File(offlineVideosDir, "video_$videoId.ts")
                    downloadHlsSegments(
                        videoId = videoId,
                        masterUrl = plan.masterManifestUrl,
                        targetHeight = plan.targetHeight,
                        userAgent = extracted.userAgent,
                        outputFile = targetFile,
                        displayTitle = displayTitle,
                        onNotificationProgress = onNotificationProgress
                    )
                    targetFile
                }
            }

            if (!outputFile.exists() || outputFile.length() <= 1024L) {
                throw IOException("Downloaded file is empty or corrupted")
            }

            val finalBytes = outputFile.length()
            repository.updateDownloadCompleted(
                videoId = videoId,
                fileBytes = finalBytes,
                localFilePath = outputFile.absolutePath
            )
            Result.success(outputFile)
        } catch (ce: CancellationException) {
            if (pausedByUser.contains(videoId)) {
                repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_PAUSED, "")
            } else if (!cancelledByUser.contains(videoId)) {
                repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_PAUSED, "")
            }
            throw ce
        } catch (e: Exception) {
            val msg = e.message?.take(140) ?: "Download failed"
            repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_FAILED, msg)
            Result.failure(e)
        }
    }

    private suspend fun downloadFileResumable(
        url: String,
        userAgent: String,
        destFile: File,
        knownTotalBytes: Long,
        onBytesProgress: suspend (downloaded: Long, totalBytes: Long) -> Unit
    ) {
        destFile.parentFile?.mkdirs()
        var downloaded = if (destFile.exists()) destFile.length() else 0L
        var totalBytes = knownTotalBytes
        if (totalBytes > 0L && downloaded >= totalBytes) {
            onBytesProgress(downloaded, totalBytes)
            return
        }

        val chunkSize = 3L * 1024L * 1024L
        var lastEmitAtMs = 0L
        var attempts = 0

        while (coroutineContext.isActive) {
            val hasRangeEnd = totalBytes > 0L
            val rangeEnd = if (hasRangeEnd) minOf(downloaded + chunkSize - 1L, totalBytes - 1L) else -1L
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
            if (hasRangeEnd) {
                reqBuilder.header("Range", "bytes=$downloaded-$rangeEnd")
            } else if (downloaded > 0L) {
                reqBuilder.header("Range", "bytes=$downloaded-")
            }

            try {
                httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.code == 416 && downloaded > 0L) {
                        return
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }
                    if (totalBytes <= 0L) {
                        val contentRange = resp.header("Content-Range")
                        val slashIdx = contentRange?.lastIndexOf('/') ?: -1
                        val parsedFromRange = if (slashIdx >= 0) {
                            contentRange?.substring(slashIdx + 1)?.trim()?.toLongOrNull()
                        } else null
                        totalBytes = parsedFromRange ?: run {
                            val cl = resp.body?.contentLength() ?: -1L
                            if (cl > 0L) downloaded + cl else 0L
                        }
                    }

                    val append = resp.code == 206 && downloaded > 0L
                    if (!append && downloaded > 0L) {
                        downloaded = 0L
                    }
                    val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty response stream")
                    FileOutputStream(destFile, append).use { out ->
                        val buf = ByteArray(32 * 1024)
                        while (coroutineContext.isActive) {
                            val read = bodyStream.read(buf)
                            if (read == -1) break
                            out.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAtMs >= 320L) {
                                lastEmitAtMs = now
                                onBytesProgress(downloaded, totalBytes)
                            }
                        }
                        out.flush()
                    }
                    attempts = 0
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (io: IOException) {
                attempts++
                if (attempts > 3) throw io
                kotlinx.coroutines.delay(500L * attempts)
                continue
            }

            onBytesProgress(downloaded, totalBytes)
            if (!hasRangeEnd || downloaded >= totalBytes) {
                break
            }
        }

        if (!coroutineContext.isActive) {
            throw CancellationException("Download paused or cancelled")
        }
    }

    private suspend fun downloadHlsSegments(
        videoId: String,
        masterUrl: String,
        targetHeight: Int,
        userAgent: String,
        outputFile: File,
        displayTitle: String,
        onNotificationProgress: (title: String, progress: Int, downloadedBytes: Long, totalBytes: Long, indeterminate: Boolean) -> Unit
    ) {
        val masterText = fetchText(masterUrl, userAgent)
        val selection = YoutubeStreamExtractor.parseHlsMasterPlaylist(masterUrl, masterText, targetHeight)
            ?: throw IOException("No playable HLS variants found")
        val mediaPlaylistUrl = selection.videoVariantUrl
        val mediaText = fetchText(mediaPlaylistUrl, userAgent)
        val segments = YoutubeStreamExtractor.parseHlsMediaSegments(mediaPlaylistUrl, mediaText)
        if (segments.isEmpty()) throw IOException("HLS playlist has no media segments")

        val partFile = File(tempPartsDir, "${videoId}_hls.ts.part")
        if (partFile.exists()) partFile.delete()
        var bytesWritten = 0L
        var lastUpdateAt = 0L

        FileOutputStream(partFile, false).use { out ->
            val buf = ByteArray(32 * 1024)
            segments.forEachIndexed { idx, segUrl ->
                if (!coroutineContext.isActive) throw CancellationException("Cancelled")
                val req = Request.Builder().url(segUrl).header("User-Agent", userAgent).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HLS segment HTTP ${resp.code}")
                    val stream = resp.body?.byteStream() ?: throw IOException("Empty HLS segment")
                    while (coroutineContext.isActive) {
                        val read = stream.read(buf)
                        if (read == -1) break
                        out.write(buf, 0, read)
                        bytesWritten += read
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastUpdateAt >= 300L || idx == segments.lastIndex) {
                    lastUpdateAt = now
                    val pct = (((idx + 1) * 98) / segments.size).coerceIn(1, 99)
                    onNotificationProgress(displayTitle, pct, bytesWritten, 0L, false)
                    repository.updateDownloadProgress(
                        videoId = videoId,
                        status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                        progress = pct,
                        downloadedBytes = bytesWritten,
                        totalBytes = 0L
                    )
                }
            }
            out.flush()
        }

        if (outputFile.exists()) outputFile.delete()
        if (!partFile.renameTo(outputFile)) {
            partFile.copyTo(outputFile, overwrite = true)
            partFile.delete()
        }
    }

    private fun fetchText(url: String, userAgent: String): String {
        val req = Request.Builder().url(url).header("User-Agent", userAgent).build()
        httpClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            return resp.body?.string().orEmpty()
        }
    }

    private fun cleanupTempFiles(videoId: String) {
        runCatching {
            tempPartsDir.listFiles()?.forEach { file ->
                if (file.name.startsWith("${videoId}_")) file.delete()
            }
        }
    }

    suspend fun exportToDeviceDownloads(item: VideoEntity): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val source = File(item.localFilePath)
            if (!source.exists() || source.length() <= 0L) {
                throw IOException("Offline file not found on device")
            }
            val safeName = item.title
                .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
                .trim()
                .take(60)
                .ifBlank { "TubeLite_${item.videoId}" }
            val ext = source.extension.ifBlank { "mp4" }
            val mime = when (ext.lowercase()) {
                "webm" -> "video/webm"
                "ts" -> "video/mp2t"
                else -> "video/mp4"
            }
            val fileName = "$safeName.$ext"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/TubeLite")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = appContext.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Unable to create Downloads entry")
                resolver.openOutputStream(uri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IOException("Unable to write to Downloads")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
                fileName
            } else {
                throw UnsupportedOperationException("Use share sheet on Android 8 and below")
            }
        }
    }

    fun buildShareOfflineIntent(item: VideoEntity): Intent? {
        val file = File(item.localFilePath)
        if (!file.exists()) return null
        val uri: Uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file
        )
        val mime = when (file.extension.lowercase()) {
            "webm" -> "video/webm"
            "ts" -> "video/mp2t"
            else -> "video/mp4"
        }
        return Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, item.title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes <= 0L) return "0 MB"
            val kb = bytes / 1024.0
            val mb = kb / 1024.0
            val gb = mb / 1024.0
            return when {
                gb >= 1.0 -> String.format(java.util.Locale.US, "%.2f GB", gb)
                mb >= 1.0 -> String.format(java.util.Locale.US, "%.1f MB", mb)
                else -> String.format(java.util.Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
            }
        }
    }
}
