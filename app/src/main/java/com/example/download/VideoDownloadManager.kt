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
import com.example.data.repository.LibraryTab
import com.example.web.YoutubeUrlHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

class VideoDownloadManager(
    context: Context,
    private val repository: LibraryRepository
) {
    interface ServiceListener {
        fun onDownloadNotificationProgress(
            title: String,
            progress: Int,
            downloadedBytes: Long,
            totalBytes: Long,
            indeterminate: Boolean
        )
        fun onDownloadTaskCompleted(videoId: String, title: String, quality: String)
        fun onAllDownloadsIdle()
    }

    private val appContext = context.applicationContext
    private val httpClient: OkHttpClient = YoutubeStreamExtractor.defaultHttpClient()
    private val extractor = YoutubeStreamExtractor(httpClient)
    private val webViewFallback = WebViewDownloadFallback(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val concurrencySemaphore = Semaphore(MAX_CONCURRENT_DOWNLOADS)

    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeCalls = ConcurrentHashMap<String, Call>()
    private val jobGenerations = ConcurrentHashMap<String, Long>()
    private val generationCounter = AtomicLong(0L)
    private val pausedByUser = ConcurrentHashMap.newKeySet<String>()
    private val cancelledByUser = ConcurrentHashMap.newKeySet<String>()
    private val serviceListeners = CopyOnWriteArraySet<ServiceListener>()

    private class StreamRejectedException(val code: Int, message: String) : IOException(message)

    val offlineVideosDir: File by lazy {
        File(appContext.filesDir, "offline_videos").apply { mkdirs() }
    }

    val tempPartsDir: File by lazy {
        File(appContext.cacheDir, "download_parts").apply { mkdirs() }
    }

    init {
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

    fun registerServiceListener(listener: ServiceListener) {
        serviceListeners.add(listener)
    }

    fun unregisterServiceListener(listener: ServiceListener) {
        serviceListeners.remove(listener)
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
        val cleanTitle = title.ifBlank { "YouTube Video" }
        pausedByUser.remove(videoId)
        cancelledByUser.remove(videoId)

        val generation = generationCounter.incrementAndGet()
        jobGenerations[videoId] = generation

        // Abort any stuck OkHttp call immediately so old coroutine unblocks without waiting for socket timeout.
        activeCalls.remove(videoId)?.cancel()
        val previousJob = activeJobs[videoId]
        previousJob?.cancel()

        val job = scope.launch(start = CoroutineStart.LAZY) {
            // Wait briefly for any superseded job of the same videoId to release files & semaphore cleanly.
            if (previousJob != null && previousJob.isActive) {
                withTimeoutOrNull(1500L) {
                    runCatching { previousJob.cancelAndJoin() }
                }
            }

            if (jobGenerations[videoId] != generation ||
                pausedByUser.contains(videoId) ||
                cancelledByUser.contains(videoId)
            ) {
                return@launch
            }

            repository.addToDownloads(
                url = normalizedUrl,
                title = cleanTitle,
                channelName = channelName,
                quality = cleanQuality,
                status = VideoEntity.DOWNLOAD_STATUS_QUEUED
            )

            VideoDownloadService.ensureServiceRunning(
                context = appContext,
                title = cleanTitle
            )

            concurrencySemaphore.withPermit {
                if (jobGenerations[videoId] != generation ||
                    pausedByUser.contains(videoId) ||
                    cancelledByUser.contains(videoId)
                ) {
                    return@withPermit
                }
                val result = executeDownloadTask(
                    videoId = videoId,
                    url = normalizedUrl,
                    initialTitle = cleanTitle,
                    initialChannel = channelName,
                    quality = cleanQuality,
                    generation = generation,
                    onNotificationProgress = { curTitle, progress, done, total, indet ->
                        if (jobGenerations[videoId] == generation) {
                            serviceListeners.forEach {
                                it.onDownloadNotificationProgress(curTitle, progress, done, total, indet)
                            }
                        }
                    }
                )
                if (result.isSuccess && jobGenerations[videoId] == generation) {
                    serviceListeners.forEach {
                        it.onDownloadTaskCompleted(videoId, cleanTitle, cleanQuality)
                    }
                }
            }
        }

        activeJobs[videoId] = job
        job.invokeOnCompletion {
            activeJobs.remove(videoId, job)
            if (activeJobs.isEmpty()) {
                serviceListeners.forEach { it.onAllDownloadsIdle() }
            }
        }
        job.start()
    }

    fun pauseDownload(videoId: String) {
        pausedByUser.add(videoId)
        generationCounter.incrementAndGet()
        activeCalls.remove(videoId)?.cancel()
        activeJobs[videoId]?.cancel()
        scope.launch {
            repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_PAUSED, "")
        }
    }

    fun cancelDownload(videoId: String) {
        cancelledByUser.add(videoId)
        pausedByUser.remove(videoId)
        generationCounter.incrementAndGet()
        activeCalls.remove(videoId)?.cancel()
        activeJobs[videoId]?.cancel()
        scope.launch {
            cleanupTempFiles(videoId)
            deleteLocalFilesForVideo(offlineVideosDir, videoId)
            repository.removeFromTab(videoId, LibraryTab.DOWNLOADS)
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
            activeCalls.remove(id)?.cancel()
            activeJobs[id]?.cancel()
        }
        runCatching {
            offlineVideosDir.listFiles()?.forEach { it.delete() }
            tempPartsDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun isDownloading(videoId: String): Boolean = activeJobs.containsKey(videoId)

    fun activeDownloadCount(): Int = activeJobs.size

    fun registerJob(videoId: String, job: Job): Long {
        val gen = generationCounter.incrementAndGet()
        jobGenerations[videoId] = gen
        activeJobs.put(videoId, job)?.cancel()
        return gen
    }

    fun unregisterJob(videoId: String, job: Job) {
        activeJobs.remove(videoId, job)
    }

    private fun ensureCurrentGeneration(videoId: String, generation: Long) {
        if (jobGenerations[videoId] != generation ||
            pausedByUser.contains(videoId) ||
            cancelledByUser.contains(videoId)
        ) {
            throw CancellationException("Download superseded, paused, or cancelled")
        }
    }

    suspend fun executeDownloadTask(
        videoId: String,
        url: String,
        initialTitle: String,
        initialChannel: String,
        quality: String,
        generation: Long,
        onNotificationProgress: (title: String, progress: Int, downloadedBytes: Long, totalBytes: Long, indeterminate: Boolean) -> Unit
    ): Result<File> = withContext(Dispatchers.IO) {
        pausedByUser.remove(videoId)
        cancelledByUser.remove(videoId)

        var displayTitle = initialTitle.ifBlank { "YouTube Video" }
        try {
            ensureCurrentGeneration(videoId, generation)
            onNotificationProgress(displayTitle, 0, 0L, 0L, true)
            repository.updateDownloadProgress(
                videoId = videoId,
                status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                progress = 0,
                downloadedBytes = 0L,
                totalBytes = 0L
            )

            var lastError: Exception? = null
            var completedResult: Pair<File, Long>? = null

            val candidatePlans = runCatching {
                extractor.extractCandidatePlans(videoId, quality)
            }.onFailure { err ->
                if (err is CancellationException) throw err
                lastError = err as? Exception ?: IOException(err.message ?: "Stream extraction failed", err)
            }.getOrDefault(emptyList())

            ensureCurrentGeneration(videoId, generation)
            val firstMeta = candidatePlans.firstOrNull()
            if (firstMeta != null) {
                if (firstMeta.title.isNotBlank()) {
                    displayTitle = firstMeta.title
                }
                repository.updateDownloadMetadata(
                    videoId = videoId,
                    title = displayTitle,
                    channelName = firstMeta.channelName.ifBlank { initialChannel },
                    durationSec = firstMeta.durationSec
                )
            }

            for ((attemptIdx, extracted) in candidatePlans.withIndex()) {
                ensureCurrentGeneration(videoId, generation)
                try {
                    completedResult = executeSinglePlan(
                        videoId = videoId,
                        displayTitle = displayTitle,
                        extracted = extracted,
                        resetPartialOnFreshPlan = attemptIdx > 0,
                        generation = generation,
                        onNotificationProgress = onNotificationProgress
                    )
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    lastError = e
                    cleanupTempFiles(videoId)
                    deleteLocalFilesForVideo(offlineVideosDir, videoId)
                }
            }

            if (completedResult == null) {
                ensureCurrentGeneration(videoId, generation)
                cleanupTempFiles(videoId)
                deleteLocalFilesForVideo(offlineVideosDir, videoId)
                val targetFile = File(offlineVideosDir, "video_$videoId.mp4")
                val partFile = File(tempPartsDir, "${videoId}_wv.mp4.part")
                completedResult = try {
                    webViewFallback.extractAndDownload(
                        videoId = videoId,
                        partFile = partFile,
                        targetFile = targetFile,
                        onMetaDiscovered = { meta ->
                            if (jobGenerations[videoId] != generation) return@extractAndDownload
                            if (meta.title.isNotBlank()) displayTitle = meta.title
                            repository.updateDownloadMetadata(
                                videoId = videoId,
                                title = displayTitle,
                                channelName = meta.channelName.ifBlank { initialChannel },
                                durationSec = meta.durationSec
                            )
                        },
                        tryOkHttpDownload = { streamUrl, ua, headers, knownTotal ->
                            ensureCurrentGeneration(videoId, generation)
                            downloadStreamWithResume(
                                videoId = videoId,
                                url = streamUrl,
                                userAgent = ua,
                                extraHeaders = headers,
                                destFile = partFile,
                                knownTotalBytes = knownTotal,
                                onBytesProgress = { done, totalBytes ->
                                    ensureCurrentGeneration(videoId, generation)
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
                        },
                        onProgress = { done, totalBytes ->
                            if (jobGenerations[videoId] != generation) return@extractAndDownload
                            val pct = if (totalBytes > 0L) ((done * 100L) / totalBytes).toInt().coerceIn(1, 99) else 0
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
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    val primaryMsg = lastError?.message?.takeIf { it.isNotBlank() }
                    val fallbackMsg = e.message?.takeIf { it.isNotBlank() }
                    val combined = when {
                        primaryMsg != null && fallbackMsg != null && primaryMsg != fallbackMsg ->
                            "$primaryMsg ($fallbackMsg)"
                        else -> fallbackMsg ?: primaryMsg ?: "Download failed"
                    }
                    throw IOException(combined, e)
                }
            }

            ensureCurrentGeneration(videoId, generation)
            val (outputFile, reportedTotalBytes) = completedResult
                ?: throw (lastError ?: IOException("Unable to download video"))

            if (!outputFile.exists() || outputFile.length() <= 1024L) {
                throw IOException("Downloaded file is empty or corrupted")
            }

            val companionAudio = findCompanionAudioFile(outputFile)
            val finalBytes = reportedTotalBytes.coerceAtLeast(
                outputFile.length() + (companionAudio?.length() ?: 0L)
            )
            repository.updateDownloadCompleted(
                videoId = videoId,
                fileBytes = finalBytes,
                localFilePath = outputFile.absolutePath
            )
            Result.success(outputFile)
        } catch (ce: CancellationException) {
            val isCurrentGeneration = jobGenerations[videoId] == generation
            if (isCurrentGeneration && !cancelledByUser.contains(videoId)) {
                repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_PAUSED, "")
            }
            throw ce
        } catch (e: Exception) {
            if (jobGenerations[videoId] == generation && !pausedByUser.contains(videoId) && !cancelledByUser.contains(videoId)) {
                val msg = e.message?.take(140) ?: "Download failed"
                repository.updateDownloadState(videoId, VideoEntity.DOWNLOAD_STATUS_FAILED, msg)
            }
            Result.failure(e)
        } finally {
            activeCalls.remove(videoId)
        }
    }

    private suspend fun executeSinglePlan(
        videoId: String,
        displayTitle: String,
        extracted: ExtractedStreamResult,
        resetPartialOnFreshPlan: Boolean,
        generation: Long,
        onNotificationProgress: (title: String, progress: Int, downloadedBytes: Long, totalBytes: Long, indeterminate: Boolean) -> Unit
    ): Pair<File, Long> {
        if (resetPartialOnFreshPlan) {
            cleanupTempFiles(videoId)
            deleteLocalFilesForVideo(offlineVideosDir, videoId)
        }
        val extraHeaders = extracted.extraHeaders
        return when (val plan = extracted.plan) {
            is DownloadPlan.MuxedStream -> {
                val targetFile = File(offlineVideosDir, "video_$videoId.mp4")
                val partFile = File(tempPartsDir, "${videoId}_muxed.mp4.part")
                deleteCompanionAudioFiles(offlineVideosDir, videoId)
                val total = plan.contentLength.coerceAtLeast(0L)
                val finalBytes = downloadStreamWithResume(
                    videoId = videoId,
                    url = plan.url,
                    userAgent = extracted.userAgent,
                    extraHeaders = extraHeaders,
                    destFile = partFile,
                    knownTotalBytes = total,
                    onBytesProgress = { done, totalBytes ->
                        ensureCurrentGeneration(videoId, generation)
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
                ensureCurrentGeneration(videoId, generation)
                moveFileToTarget(partFile, targetFile)
                targetFile to finalBytes
            }

            is DownloadPlan.AdaptiveSplit -> {
                val videoExt = if (plan.isWebm) "webm" else "mp4"
                val audioExt = if (plan.isWebm) "webm" else "m4a"
                val targetVideoFile = File(offlineVideosDir, "video_$videoId.$videoExt")
                val targetAudioFile = File(offlineVideosDir, "video_$videoId.audio.$audioExt")
                val audioPart = File(tempPartsDir, "${videoId}_audio.$audioExt.part")
                val videoPart = File(tempPartsDir, "${videoId}_video.$videoExt.part")

                val estTotal = (plan.videoBytes + plan.audioBytes).coerceAtLeast(0L)
                var audioDone = if (targetAudioFile.exists()) targetAudioFile.length() else 0L

                if (!targetAudioFile.exists() || targetAudioFile.length() <= 512L ||
                    (plan.audioBytes > 0L && kotlin.math.abs(targetAudioFile.length() - plan.audioBytes) > 2048L)
                ) {
                    if (targetAudioFile.exists() && plan.audioBytes > 0L && kotlin.math.abs(targetAudioFile.length() - plan.audioBytes) > 2048L) {
                        targetAudioFile.delete()
                        audioDone = 0L
                    }
                    downloadStreamWithResume(
                        videoId = videoId,
                        url = plan.audioUrl,
                        userAgent = extracted.userAgent,
                        extraHeaders = extraHeaders,
                        destFile = audioPart,
                        knownTotalBytes = plan.audioBytes,
                        onBytesProgress = { done, actualAudioTotal ->
                            ensureCurrentGeneration(videoId, generation)
                            audioDone = done
                            val combinedTotal = (plan.videoBytes + actualAudioTotal).coerceAtLeast(estTotal)
                            val pct = if (combinedTotal > 0L) ((audioDone * 99L) / combinedTotal).toInt().coerceIn(0, 99) else 5
                            onNotificationProgress(displayTitle, pct, audioDone, combinedTotal, combinedTotal <= 0L)
                            repository.updateDownloadProgress(
                                videoId = videoId,
                                status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                                progress = pct,
                                downloadedBytes = audioDone,
                                totalBytes = combinedTotal
                            )
                        }
                    )
                    ensureCurrentGeneration(videoId, generation)
                    moveFileToTarget(audioPart, targetAudioFile)
                    audioDone = targetAudioFile.length()
                }

                val finalVideoBytes = downloadStreamWithResume(
                    videoId = videoId,
                    url = plan.videoUrl,
                    userAgent = extracted.userAgent,
                    extraHeaders = extraHeaders,
                    destFile = videoPart,
                    knownTotalBytes = plan.videoBytes,
                    onBytesProgress = { done, actualVideoTotal ->
                        ensureCurrentGeneration(videoId, generation)
                        val combinedTotal = (audioDone + actualVideoTotal).coerceAtLeast(audioDone + plan.videoBytes)
                        val combinedDone = audioDone + done
                        val pct = if (combinedTotal > 0L) ((combinedDone * 100L) / combinedTotal).toInt().coerceIn(1, 99) else 50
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
                ensureCurrentGeneration(videoId, generation)
                moveFileToTarget(videoPart, targetVideoFile)
                targetVideoFile to (targetAudioFile.length() + finalVideoBytes)
            }

            is DownloadPlan.HlsStream -> {
                downloadHlsDirectly(
                    videoId = videoId,
                    masterUrl = plan.masterManifestUrl,
                    targetHeight = plan.targetHeight,
                    userAgent = extracted.userAgent,
                    extraHeaders = extraHeaders,
                    displayTitle = displayTitle,
                    onNotificationProgress = onNotificationProgress
                )
            }
        }
    }

    private fun moveFileToTarget(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private suspend fun downloadStreamWithResume(
        videoId: String,
        url: String,
        userAgent: String,
        extraHeaders: Map<String, String> = emptyMap(),
        destFile: File,
        knownTotalBytes: Long,
        onBytesProgress: suspend (downloaded: Long, totalBytes: Long) -> Unit
    ): Long {
        destFile.parentFile?.mkdirs()
        var downloaded = if (destFile.exists()) destFile.length() else 0L
        var totalBytes = knownTotalBytes
        if (totalBytes > 0L && downloaded > totalBytes) {
            // Partial file came from a larger quality/format; discard and start cleanly from byte 0
            destFile.delete()
            downloaded = 0L
        } else if (totalBytes > 0L && downloaded == totalBytes) {
            onBytesProgress(downloaded, totalBytes)
            return downloaded
        }

        var lastEmitAtMs = 0L
        var attempts = 0

        while (coroutineContext.isActive) {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
            extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            // Send plain GET when starting at byte 0; only use open-ended Range on resume after drop.
            // YouTube CDN edge servers frequently 403 repeated small chunked Range requests from byte 0.
            if (downloaded > 0L) {
                reqBuilder.header("Range", "bytes=$downloaded-")
            }

            val call = httpClient.newCall(reqBuilder.build())
            activeCalls[videoId] = call
            try {
                call.execute().use { resp ->
                    if (resp.code == 416) {
                        if (downloaded > 0L && (totalBytes <= 0L || downloaded >= totalBytes)) {
                            return downloaded
                        }
                        if (destFile.exists()) destFile.delete()
                        downloaded = 0L
                        attempts++
                        if (attempts > 3) throw StreamRejectedException(416, "HTTP 416 Range not satisfiable")
                        return@use
                    }

                    if (resp.code == 403 || resp.code == 410 || resp.code == 404) {
                        throw StreamRejectedException(resp.code, "Stream URL rejected with HTTP ${resp.code}")
                    }
                    if (!resp.isSuccessful) {
                        throw IOException("HTTP ${resp.code}")
                    }

                    val contentRange = resp.header("Content-Range")
                    val slashIdx = contentRange?.lastIndexOf('/') ?: -1
                    val parsedFromRange = if (slashIdx >= 0) {
                        contentRange?.substring(slashIdx + 1)?.trim()?.toLongOrNull()
                    } else null

                    if (resp.code == 206 && knownTotalBytes > 0L && parsedFromRange != null &&
                        kotlin.math.abs(parsedFromRange - knownTotalBytes) > 2048L
                    ) {
                        // Partial temp file belongs to a different format/quality; restart from byte 0
                        if (destFile.exists()) destFile.delete()
                        downloaded = 0L
                        return@use
                    }

                    val append = resp.code == 206 && downloaded > 0L
                    if (!append && downloaded > 0L) {
                        downloaded = 0L
                    }

                    if (totalBytes <= 0L) {
                        totalBytes = parsedFromRange ?: run {
                            val cl = resp.body?.contentLength() ?: -1L
                            if (cl > 0L) downloaded + cl else 0L
                        }
                    }

                    val bodyStream = resp.body?.byteStream() ?: throw IOException("Empty response stream")
                    FileOutputStream(destFile, append).use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (coroutineContext.isActive) {
                            val read = bodyStream.read(buf)
                            if (read == -1) break
                            out.write(buf, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitAtMs >= 260L) {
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
            } catch (sre: StreamRejectedException) {
                throw sre
            } catch (io: IOException) {
                attempts++
                if (attempts > 5) throw io
                delay(450L * attempts)
                continue
            }

            onBytesProgress(downloaded, totalBytes)
            if (totalBytes <= 0L || downloaded >= totalBytes) {
                break
            }
            // Stream ended early without reaching totalBytes; retry open-ended Range from `downloaded`.
            attempts++
            if (attempts > 5) {
                throw IOException("Stream ended early at $downloaded / $totalBytes bytes")
            }
            delay(400L * attempts)
        }

        if (!coroutineContext.isActive) {
            throw CancellationException("Download paused or cancelled")
        }
        return downloaded.coerceAtLeast(destFile.length())
    }

    private suspend fun downloadHlsDirectly(
        videoId: String,
        masterUrl: String,
        targetHeight: Int,
        userAgent: String,
        extraHeaders: Map<String, String> = emptyMap(),
        displayTitle: String,
        onNotificationProgress: (title: String, progress: Int, downloadedBytes: Long, totalBytes: Long, indeterminate: Boolean) -> Unit
    ): Pair<File, Long> {
        val masterText = fetchText(masterUrl, userAgent, extraHeaders)
        val selection = YoutubeStreamExtractor.parseHlsMasterPlaylist(masterUrl, masterText, targetHeight)
            ?: throw IOException("No playable HLS variants found")

        val videoPlaylistText = fetchText(selection.videoVariantUrl, userAgent, extraHeaders)
        val videoSegments = YoutubeStreamExtractor.parseHlsMediaSegments(selection.videoVariantUrl, videoPlaylistText)
        if (videoSegments.isEmpty()) throw IOException("HLS playlist has no video segments")

        val audioSegments = if (!selection.audioPlaylistUrl.isNullOrBlank()) {
            val audioPlaylistText = fetchText(selection.audioPlaylistUrl, userAgent, extraHeaders)
            YoutubeStreamExtractor.parseHlsMediaSegments(selection.audioPlaylistUrl, audioPlaylistText)
        } else {
            emptyList()
        }

        val isVideoMp4 = videoPlaylistText.contains("#EXT-X-MAP:")
        val videoExt = if (isVideoMp4) "mp4" else "ts"
        val targetVideoFile = File(offlineVideosDir, "video_$videoId.$videoExt")
        val totalSegments = (videoSegments.size + audioSegments.size).coerceAtLeast(1)
        var completedSegments = 0
        var totalBytesWritten = 0L

        if (audioSegments.isNotEmpty()) {
            val audioPlaylistTextIsMp4 = audioSegments.firstOrNull()?.contains(".m4") == true || isVideoMp4
            val audioExt = if (audioPlaylistTextIsMp4) "m4a" else "ts"
            val audioPart = File(tempPartsDir, "${videoId}_hls_audio.$audioExt.part")
            val targetAudioFile = File(offlineVideosDir, "video_$videoId.audio.$audioExt")
            totalBytesWritten += downloadSegmentList(
                segments = audioSegments,
                userAgent = userAgent,
                extraHeaders = extraHeaders,
                partFile = audioPart,
                onSegmentFinished = { addedBytes ->
                    completedSegments++
                    val pct = ((completedSegments * 99) / totalSegments).coerceIn(1, 99)
                    onNotificationProgress(displayTitle, pct, totalBytesWritten + addedBytes, 0L, false)
                    repository.updateDownloadProgress(
                        videoId = videoId,
                        status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                        progress = pct,
                        downloadedBytes = totalBytesWritten + addedBytes,
                        totalBytes = 0L
                    )
                }
            )
            moveFileToTarget(audioPart, targetAudioFile)
        }

        val videoPart = File(tempPartsDir, "${videoId}_hls_video.$videoExt.part")
        totalBytesWritten += downloadSegmentList(
            segments = videoSegments,
            userAgent = userAgent,
            extraHeaders = extraHeaders,
            partFile = videoPart,
            onSegmentFinished = { addedBytes ->
                completedSegments++
                val pct = ((completedSegments * 99) / totalSegments).coerceIn(1, 99)
                onNotificationProgress(displayTitle, pct, totalBytesWritten + addedBytes, 0L, false)
                repository.updateDownloadProgress(
                    videoId = videoId,
                    status = VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                    progress = pct,
                    downloadedBytes = totalBytesWritten + addedBytes,
                    totalBytes = 0L
                )
            }
        )
        moveFileToTarget(videoPart, targetVideoFile)
        return targetVideoFile to totalBytesWritten
    }

    private suspend fun downloadSegmentList(
        segments: List<String>,
        userAgent: String,
        extraHeaders: Map<String, String> = emptyMap(),
        partFile: File,
        onSegmentFinished: suspend (accumulatedFileBytes: Long) -> Unit
    ): Long {
        if (partFile.exists()) partFile.delete()
        var bytesWritten = 0L
        var lastUiUpdateAt = 0L
        FileOutputStream(partFile, false).use { out ->
            val buf = ByteArray(64 * 1024)
            segments.forEachIndexed { idx, segUrl ->
                if (!coroutineContext.isActive) throw CancellationException("Cancelled")
                var segAttempts = 0
                while (coroutineContext.isActive) {
                    try {
                        val reqBuilder = Request.Builder().url(segUrl).header("User-Agent", userAgent)
                        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
                        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                            if (resp.code == 403 || resp.code == 410) {
                                throw StreamRejectedException(resp.code, "HLS segment HTTP ${resp.code}")
                            }
                            if (!resp.isSuccessful) throw IOException("HLS segment HTTP ${resp.code}")
                            val stream = resp.body?.byteStream() ?: throw IOException("Empty HLS segment")
                            while (coroutineContext.isActive) {
                                val read = stream.read(buf)
                                if (read == -1) break
                                out.write(buf, 0, read)
                                bytesWritten += read
                            }
                        }
                        break
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (sre: StreamRejectedException) {
                        throw sre
                    } catch (io: IOException) {
                        segAttempts++
                        if (segAttempts > 3) throw io
                        delay(300L * segAttempts)
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastUiUpdateAt >= 260L || idx == segments.lastIndex) {
                    lastUiUpdateAt = now
                    onSegmentFinished(bytesWritten)
                }
            }
            out.flush()
        }
        return bytesWritten
    }

    private fun fetchText(url: String, userAgent: String, extraHeaders: Map<String, String> = emptyMap()): String {
        val reqBuilder = Request.Builder().url(url).header("User-Agent", userAgent)
        extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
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
            val sourceVideo = File(item.localFilePath)
            if (!sourceVideo.exists() || sourceVideo.length() <= 0L) {
                throw IOException("Offline file not found on device")
            }
            val companionAudio = findCompanionAudioFile(sourceVideo)
            var tempMuxed: File? = null
            val exportSource = if (companionAudio != null && companionAudio.exists()) {
                val isWebm = sourceVideo.extension.equals("webm", ignoreCase = true)
                val ext = if (isWebm) "webm" else "mp4"
                val candidateOut = File(tempPartsDir, "export_${item.videoId}.$ext")
                val muxedOk = runCatching {
                    Mp4StreamMuxer.muxVideoAndAudio(
                        videoFile = sourceVideo,
                        audioFile = companionAudio,
                        outputFile = candidateOut,
                        isWebm = isWebm,
                        shouldContinue = { true }
                    )
                    candidateOut.exists() && candidateOut.length() > 1024L
                }.getOrDefault(false)
                if (muxedOk) {
                    tempMuxed = candidateOut
                    candidateOut
                } else {
                    candidateOut.delete()
                    sourceVideo
                }
            } else {
                sourceVideo
            }

            try {
                val safeName = item.title
                    .replace(Regex("[^a-zA-Z0-9._\\- ]"), "_")
                    .trim()
                    .take(60)
                    .ifBlank { "TubeLite_${item.videoId}" }
                val ext = exportSource.extension.ifBlank { "mp4" }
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
                        exportSource.inputStream().use { input -> input.copyTo(out) }
                    } ?: throw IOException("Unable to write to Downloads")
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    fileName
                } else {
                    throw UnsupportedOperationException("Use share sheet on Android 8 and below")
                }
            } finally {
                tempMuxed?.delete()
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
        private const val MAX_CONCURRENT_DOWNLOADS = 2

        fun findCompanionAudioFile(videoFile: File): File? {
            val parent = videoFile.parentFile ?: return null
            val baseName = videoFile.nameWithoutExtension
            val candidates = listOf("m4a", "webm", "aac", "ts").map { ext ->
                File(parent, "$baseName.audio.$ext")
            }
            return candidates.firstOrNull { it.exists() && it.length() > 512L }
        }

        fun deleteCompanionAudioFiles(dir: File, videoId: String) {
            runCatching {
                listOf("m4a", "webm", "aac", "ts").forEach { ext ->
                    File(dir, "video_$videoId.audio.$ext").delete()
                }
            }
        }

        fun deleteLocalFilesForVideo(dir: File, videoId: String) {
            runCatching {
                listOf("mp4", "webm", "ts").forEach { ext ->
                    File(dir, "video_$videoId.$ext").delete()
                }
                deleteCompanionAudioFiles(dir, videoId)
            }
        }

        fun deleteOfflineAssetsForFile(videoFilePath: String) {
            if (videoFilePath.isBlank()) return
            runCatching {
                val videoFile = File(videoFilePath)
                findCompanionAudioFile(videoFile)?.delete()
                videoFile.delete()
            }
        }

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
