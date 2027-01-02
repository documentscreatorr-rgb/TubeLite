package com.example.data.repository

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import android.net.Uri
import com.example.data.local.ChannelDao
import com.example.data.local.ChannelEntity
import com.example.data.local.VideoDao
import com.example.data.local.VideoEntity
import com.example.web.YoutubeUrlHelper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import org.json.JSONArray

enum class LibraryTab {
    HISTORY,
    WATCH_LATER,
    BOOKMARKS,
    DOWNLOADS
}

enum class ThemePreference(val value: Int, val nightMode: Int) {
    SYSTEM(0, AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    DARK(1, AppCompatDelegate.MODE_NIGHT_YES),
    LIGHT(2, AppCompatDelegate.MODE_NIGHT_NO);

    companion object {
        fun fromValue(value: Int): ThemePreference = entries.firstOrNull { it.value == value } ?: SYSTEM
    }
}

data class NotInterestedProfile(
    val videoIds: List<String> = emptyList(),
    val channelWeights: Map<String, Int> = emptyMap(),
    val topicWeights: Map<String, Int> = emptyMap()
) {
    fun toJsonString(): String {
        val sb = StringBuilder(256)
        sb.append("{\"videoIds\":[")
        videoIds.forEachIndexed { idx, id ->
            if (idx > 0) sb.append(',')
            sb.append(escapeJson(id))
        }
        sb.append("],\"channels\":{")
        var first = true
        channelWeights.forEach { (k, v) ->
            if (!first) sb.append(',')
            first = false
            sb.append(escapeJson(k)).append(':').append(v)
        }
        sb.append("},\"topics\":{")
        first = true
        topicWeights.forEach { (k, v) ->
            if (!first) sb.append(',')
            first = false
            sb.append(escapeJson(k)).append(':').append(v)
        }
        sb.append("}}")
        return sb.toString()
    }

    companion object {
        fun escapeJson(value: String): String {
            val sb = StringBuilder(value.length + 4)
            sb.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> {
                        if (ch.code < 0x20) {
                            sb.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}

data class NotInterestedUndoSnapshot(
    val videoId: String,
    val previousProfile: NotInterestedProfile
)

class LibraryRepository(
    context: Context,
    private val videoDao: VideoDao,
    private val channelDao: ChannelDao
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val historyFlow: Flow<List<VideoEntity>> = videoDao.observeHistory()
    val watchLaterFlow: Flow<List<VideoEntity>> = videoDao.observeWatchLater()
    val bookmarksFlow: Flow<List<VideoEntity>> = videoDao.observeBookmarks()
    val downloadsFlow: Flow<List<VideoEntity>> = videoDao.observeDownloads()
    val subscriptionsFlow: Flow<List<ChannelEntity>> = channelDao.observeAll()

    private val _appSettings = MutableStateFlow(loadSettings())
    val appSettings: StateFlow<AppSettings> = _appSettings.asStateFlow()

    private val _blockedCount = MutableStateFlow(prefs.getInt(KEY_BLOCKED_COUNT, 0))
    val blockedCount: StateFlow<Int> = _blockedCount.asStateFlow()

    private val _searchHistory = MutableStateFlow(loadSearchHistory())
    val searchHistoryFlow: StateFlow<List<String>> = _searchHistory.asStateFlow()

    private val _notInterestedProfile = MutableStateFlow(loadNotInterestedProfile())
    val notInterestedProfileFlow: StateFlow<NotInterestedProfile> = _notInterestedProfile.asStateFlow()

    // Convenience accessors synced with appSettings
    val adBlockEnabled: Flow<Boolean> = _appSettings.map { it.adBlockEnabled }
    val themePreference: ThemePreference get() = _appSettings.value.themePreference

    private fun loadSettings(): AppSettings {
        return AppSettings(
            adBlockEnabled = prefs.getBoolean(KEY_AD_BLOCK_ENABLED, true),
            autoPipEnabled = prefs.getBoolean(KEY_AUTO_PIP_ENABLED, true),
            themePreference = ThemePreference.fromValue(
                prefs.getInt(KEY_THEME_PREFERENCE, ThemePreference.SYSTEM.value)
            ),
            defaultPlaybackSpeed = prefs.getFloat(KEY_DEFAULT_SPEED, 1.0f),
            autoCaptionsEnabled = prefs.getBoolean(KEY_AUTO_CAPTIONS, false),
            loopVideoEnabled = prefs.getBoolean(KEY_LOOP_VIDEO, false),
            hideShortsEnabled = prefs.getBoolean(KEY_HIDE_SHORTS, false),
            playbackInFeedsEnabled = prefs.getBoolean(KEY_PLAYBACK_IN_FEEDS, true),
            cleanPlayerEnabled = prefs.getBoolean(KEY_CLEAN_PLAYER, false),
            swipeRefreshEnabled = prefs.getBoolean(KEY_SWIPE_REFRESH, true),
            keepScreenOnEnabled = prefs.getBoolean(KEY_KEEP_SCREEN_ON, true),
            pauseHistoryEnabled = prefs.getBoolean(KEY_PAUSE_HISTORY, false),
            incognitoModeEnabled = prefs.getBoolean(KEY_INCOGNITO_MODE, false),
            preferredRegionCode = prefs.getString(KEY_PREFERRED_REGION, "").orEmpty()
        )
    }

    private fun updateSettings(transform: AppSettings.() -> AppSettings) {
        val next = _appSettings.value.transform()
        _appSettings.value = next
    }

    fun setAdBlockEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AD_BLOCK_ENABLED, enabled).apply()
        updateSettings { copy(adBlockEnabled = enabled) }
    }

    fun setAutoPipEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_PIP_ENABLED, enabled).apply()
        updateSettings { copy(autoPipEnabled = enabled) }
    }

    fun setThemePreference(preference: ThemePreference) {
        prefs.edit().putInt(KEY_THEME_PREFERENCE, preference.value).apply()
        updateSettings { copy(themePreference = preference) }
    }

    fun setDefaultPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.25f, 2.0f)
        prefs.edit().putFloat(KEY_DEFAULT_SPEED, clamped).apply()
        updateSettings { copy(defaultPlaybackSpeed = clamped) }
    }

    fun setAutoCaptionsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AUTO_CAPTIONS, enabled).apply()
        updateSettings { copy(autoCaptionsEnabled = enabled) }
    }

    fun setLoopVideoEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOOP_VIDEO, enabled).apply()
        updateSettings { copy(loopVideoEnabled = enabled) }
    }

    fun setHideShortsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_SHORTS, enabled).apply()
        updateSettings { copy(hideShortsEnabled = enabled) }
    }

    fun setPlaybackInFeedsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PLAYBACK_IN_FEEDS, enabled).apply()
        updateSettings { copy(playbackInFeedsEnabled = enabled) }
    }

    fun setCleanPlayerEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_CLEAN_PLAYER, enabled).apply()
        updateSettings { copy(cleanPlayerEnabled = enabled) }
    }

    fun setSwipeRefreshEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_SWIPE_REFRESH, enabled).apply()
        updateSettings { copy(swipeRefreshEnabled = enabled) }
    }

    fun setKeepScreenOnEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_SCREEN_ON, enabled).apply()
        updateSettings { copy(keepScreenOnEnabled = enabled) }
    }

    fun setPauseHistoryEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_PAUSE_HISTORY, enabled).apply()
        updateSettings { copy(pauseHistoryEnabled = enabled) }
    }

    fun setIncognitoModeEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_INCOGNITO_MODE, enabled).apply()
        updateSettings { copy(incognitoModeEnabled = enabled) }
    }

    fun setPreferredRegionCode(regionCode: String) {
        prefs.edit().putString(KEY_PREFERRED_REGION, regionCode).apply()
        updateSettings { copy(preferredRegionCode = regionCode) }
    }

    fun resetAppSettings() {
        val defaults = AppSettings()
        prefs.edit()
            .putBoolean(KEY_AD_BLOCK_ENABLED, defaults.adBlockEnabled)
            .putBoolean(KEY_AUTO_PIP_ENABLED, defaults.autoPipEnabled)
            .putInt(KEY_THEME_PREFERENCE, defaults.themePreference.value)
            .putFloat(KEY_DEFAULT_SPEED, defaults.defaultPlaybackSpeed)
            .putBoolean(KEY_AUTO_CAPTIONS, defaults.autoCaptionsEnabled)
            .putBoolean(KEY_LOOP_VIDEO, defaults.loopVideoEnabled)
            .putBoolean(KEY_HIDE_SHORTS, defaults.hideShortsEnabled)
            .putBoolean(KEY_PLAYBACK_IN_FEEDS, defaults.playbackInFeedsEnabled)
            .putBoolean(KEY_CLEAN_PLAYER, defaults.cleanPlayerEnabled)
            .putBoolean(KEY_SWIPE_REFRESH, defaults.swipeRefreshEnabled)
            .putBoolean(KEY_KEEP_SCREEN_ON, defaults.keepScreenOnEnabled)
            .putBoolean(KEY_PAUSE_HISTORY, defaults.pauseHistoryEnabled)
            .putBoolean(KEY_INCOGNITO_MODE, defaults.incognitoModeEnabled)
            .putString(KEY_PREFERRED_REGION, defaults.preferredRegionCode)
            .apply()
        _appSettings.value = defaults
    }

    private var lastBlockedCountPersistedAtMs = 0L
    private var lastPersistedBlockedCount = -1

    fun setBlockedCount(count: Int) {
        val safe = count.coerceAtLeast(0)
        _blockedCount.value = safe
        val now = android.os.SystemClock.uptimeMillis()
        if (safe == 0 ||
            lastPersistedBlockedCount < 0 ||
            kotlin.math.abs(safe - lastPersistedBlockedCount) >= 8 ||
            (now - lastBlockedCountPersistedAtMs) >= 2500L
        ) {
            lastPersistedBlockedCount = safe
            lastBlockedCountPersistedAtMs = now
            prefs.edit().putInt(KEY_BLOCKED_COUNT, safe).apply()
        }
    }

    fun observeVideoByUrl(url: String?): Flow<VideoEntity?>? {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return null
        return videoDao.observeById(videoId)
    }

    suspend fun getVideoByUrl(url: String?): VideoEntity? {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return null
        return videoDao.getById(videoId)
    }

    suspend fun recordWatchHistory(url: String, title: String, channelName: String) {
        val settings = _appSettings.value
        if (settings.pauseHistoryEnabled || settings.incognitoModeEnabled) return
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        val existing = videoDao.getById(videoId)
        val cleanTitle = title.trim().ifBlank { existing?.title.orEmpty().ifBlank { "YouTube Video" } }
        val cleanChannel = channelName.trim().ifBlank { existing?.channelName.orEmpty() }
        val updated = (existing ?: VideoEntity(
            videoId = videoId,
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId)
        )).copy(
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId),
            isHistory = true,
            lastWatchedAt = System.currentTimeMillis()
        )
        videoDao.upsert(updated)
    }

    suspend fun savePlaybackProgress(url: String, positionSec: Int, durationSec: Int) {
        val settings = _appSettings.value
        if (settings.pauseHistoryEnabled || settings.incognitoModeEnabled) return
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        val safeDuration = durationSec.coerceAtLeast(0)
        val isCompleted = safeDuration > VideoEntity.END_BUFFER_SECONDS && (
            positionSec >= safeDuration - VideoEntity.END_BUFFER_SECONDS ||
                positionSec.toFloat() / safeDuration.toFloat() >= 0.95f
            )
        val savedPos = when {
            isCompleted -> 0
            positionSec >= VideoEntity.MIN_RESUME_SECONDS -> positionSec
            else -> return
        }
        val existing = videoDao.getById(videoId)
        val now = System.currentTimeMillis()
        if (existing != null) {
            videoDao.updatePlaybackProgress(
                videoId = videoId,
                positionSec = savedPos,
                durationSec = if (safeDuration > 0) safeDuration else existing.durationSec,
                updatedAt = now
            )
        } else {
            videoDao.upsert(
                VideoEntity(
                    videoId = videoId,
                    url = YoutubeUrlHelper.buildWatchUrl(videoId),
                    title = "YouTube Video",
                    channelName = "",
                    thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId),
                    isHistory = true,
                    lastWatchedAt = now,
                    lastPositionSec = savedPos,
                    durationSec = safeDuration
                )
            )
        }
    }

    suspend fun getResumePositionSec(url: String?): Int {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return 0
        val existing = videoDao.getById(videoId) ?: return 0
        return if (existing.hasIncompleteProgress()) existing.lastPositionSec else 0
    }

    suspend fun clearResumePosition(url: String?) {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        val existing = videoDao.getById(videoId) ?: return
        videoDao.updatePlaybackProgress(
            videoId = videoId,
            positionSec = 0,
            durationSec = existing.durationSec,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun saveOfflinePlaybackPosition(videoId: String, positionSec: Int, durationSec: Int) {
        if (videoId.isBlank() || _appSettings.value.incognitoModeEnabled) return
        val existing = videoDao.getById(videoId) ?: return
        val safeDuration = durationSec.coerceAtLeast(existing.durationSec).coerceAtLeast(0)
        val isCompleted = safeDuration > VideoEntity.END_BUFFER_SECONDS && (
            positionSec >= safeDuration - VideoEntity.END_BUFFER_SECONDS ||
                positionSec.toFloat() / safeDuration.toFloat() >= 0.95f
            )
        val savedPos = when {
            isCompleted -> 0
            positionSec >= VideoEntity.MIN_RESUME_SECONDS -> positionSec
            else -> 0
        }
        videoDao.updatePlaybackProgress(
            videoId = videoId,
            positionSec = savedPos,
            durationSec = safeDuration,
            updatedAt = System.currentTimeMillis()
        )
    }

    suspend fun isWatchLater(url: String): Boolean {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return false
        return videoDao.getById(videoId)?.isWatchLater == true
    }

    suspend fun toggleWatchLater(url: String, title: String, channelName: String): Boolean {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return false
        val existing = videoDao.getById(videoId)
        val newValue = !(existing?.isWatchLater ?: false)
        val cleanTitle = title.trim().ifBlank { existing?.title.orEmpty().ifBlank { "YouTube Video" } }
        val cleanChannel = channelName.trim().ifBlank { existing?.channelName.orEmpty() }
        val updated = (existing ?: VideoEntity(
            videoId = videoId,
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId)
        )).copy(
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId),
            isWatchLater = newValue,
            watchLaterAt = if (newValue) System.currentTimeMillis() else 0L
        )
        videoDao.upsert(updated)
        if (!newValue) {
            videoDao.purgeOrphanedEntries()
        }
        return newValue
    }

    suspend fun toggleBookmark(url: String, title: String, channelName: String): Boolean {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return false
        val existing = videoDao.getById(videoId)
        val newValue = !(existing?.isBookmark ?: false)
        val cleanTitle = title.trim().ifBlank { existing?.title.orEmpty().ifBlank { "YouTube Video" } }
        val cleanChannel = channelName.trim().ifBlank { existing?.channelName.orEmpty() }
        val updated = (existing ?: VideoEntity(
            videoId = videoId,
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId)
        )).copy(
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId),
            isBookmark = newValue,
            bookmarkedAt = if (newValue) System.currentTimeMillis() else 0L
        )
        videoDao.upsert(updated)
        if (!newValue) {
            videoDao.purgeOrphanedEntries()
        }
        return newValue
    }

    fun getPreferredDownloadQuality(): String {
        return prefs.getString(KEY_PREFERRED_DOWNLOAD_QUALITY, "720p").orEmpty().ifBlank { "720p" }
    }

    fun setPreferredDownloadQuality(quality: String) {
        prefs.edit().putString(KEY_PREFERRED_DOWNLOAD_QUALITY, quality).apply()
    }

    suspend fun addToDownloads(
        url: String,
        title: String,
        channelName: String,
        quality: String = "",
        status: String = VideoEntity.DOWNLOAD_STATUS_QUEUED
    ) {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        val existing = videoDao.getById(videoId)
        val cleanTitle = title.trim().ifBlank { existing?.title.orEmpty().ifBlank { "YouTube Video" } }
        val cleanChannel = channelName.trim().ifBlank { existing?.channelName.orEmpty() }
        val resolvedQuality = quality.trim().ifBlank { existing?.downloadQuality.orEmpty().ifBlank { getPreferredDownloadQuality() } }
        val updated = (existing ?: VideoEntity(
            videoId = videoId,
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId)
        )).copy(
            url = YoutubeUrlHelper.buildWatchUrl(videoId),
            title = cleanTitle,
            channelName = cleanChannel,
            thumbnailUrl = YoutubeUrlHelper.buildThumbnailUrl(videoId),
            isDownload = true,
            downloadAt = System.currentTimeMillis(),
            downloadQuality = resolvedQuality,
            downloadStatus = status,
            downloadProgress = if (status == VideoEntity.DOWNLOAD_STATUS_COMPLETED) 100 else 0,
            downloadedBytes = 0L,
            totalBytes = 0L,
            localFilePath = if (status == VideoEntity.DOWNLOAD_STATUS_QUEUED) "" else existing?.localFilePath.orEmpty(),
            downloadError = ""
        )
        videoDao.upsert(updated)
    }

    suspend fun getAllDownloads(): List<VideoEntity> = videoDao.getAllDownloads()

    suspend fun getVideoById(videoId: String): VideoEntity? = videoDao.getById(videoId)

    suspend fun updateDownloadMetadata(videoId: String, title: String, channelName: String, durationSec: Int) {
        val existing = videoDao.getById(videoId) ?: return
        val nextTitle = title.trim().takeIf { it.isNotBlank() && !it.equals("YouTube", ignoreCase = true) }
            ?: existing.title
        val nextChannel = channelName.trim().takeIf { it.isNotBlank() } ?: existing.channelName
        val nextDur = if (durationSec > 0) durationSec else existing.durationSec
        if (nextTitle != existing.title || nextChannel != existing.channelName || nextDur != existing.durationSec) {
            videoDao.upsert(
                existing.copy(
                    title = nextTitle,
                    channelName = nextChannel,
                    durationSec = nextDur
                )
            )
        }
    }

    suspend fun updateDownloadProgress(
        videoId: String,
        status: String,
        progress: Int,
        downloadedBytes: Long,
        totalBytes: Long
    ) {
        videoDao.updateDownloadProgress(
            videoId = videoId,
            status = status,
            progress = progress.coerceIn(0, 100),
            downloadedBytes = downloadedBytes.coerceAtLeast(0L),
            totalBytes = totalBytes.coerceAtLeast(0L)
        )
    }

    suspend fun updateDownloadCompleted(
        videoId: String,
        fileBytes: Long,
        localFilePath: String
    ) {
        videoDao.updateDownloadCompleted(
            videoId = videoId,
            fileBytes = fileBytes.coerceAtLeast(0L),
            localFilePath = localFilePath
        )
    }

    suspend fun updateDownloadState(videoId: String, status: String, error: String = "") {
        videoDao.updateDownloadState(videoId = videoId, status = status, error = error)
    }

    suspend fun removeFromTab(videoId: String, tab: LibraryTab) {
        val existing = videoDao.getById(videoId) ?: return
        val updated = when (tab) {
            LibraryTab.HISTORY -> existing.copy(isHistory = false, lastWatchedAt = 0L)
            LibraryTab.WATCH_LATER -> existing.copy(isWatchLater = false, watchLaterAt = 0L)
            LibraryTab.BOOKMARKS -> existing.copy(isBookmark = false, bookmarkedAt = 0L)
            LibraryTab.DOWNLOADS -> {
                if (existing.localFilePath.isNotBlank()) {
                    com.example.download.VideoDownloadManager.deleteOfflineAssetsForFile(existing.localFilePath)
                }
                existing.copy(
                    isDownload = false,
                    downloadAt = 0L,
                    downloadQuality = "",
                    downloadStatus = VideoEntity.DOWNLOAD_STATUS_NONE,
                    downloadProgress = 0,
                    downloadedBytes = 0L,
                    totalBytes = 0L,
                    localFilePath = "",
                    downloadError = ""
                )
            }
        }
        videoDao.upsert(updated)
        videoDao.purgeOrphanedEntries()
    }

    suspend fun clearTab(tab: LibraryTab) {
        when (tab) {
            LibraryTab.HISTORY -> videoDao.clearHistoryFlags()
            LibraryTab.WATCH_LATER -> videoDao.clearWatchLaterFlags()
            LibraryTab.BOOKMARKS -> videoDao.clearBookmarkFlags()
            LibraryTab.DOWNLOADS -> {
                videoDao.getAllDownloads().forEach { item ->
                    if (item.localFilePath.isNotBlank()) {
                        com.example.download.VideoDownloadManager.deleteOfflineAssetsForFile(item.localFilePath)
                    }
                }
                videoDao.clearDownloadFlags()
            }
        }
        videoDao.purgeOrphanedEntries()
    }

    fun normalizeChannelKey(channelName: String, channelUrl: String): String {
        val trimmedUrl = channelUrl.trim()
        if (trimmedUrl.isNotBlank()) {
            val uri = runCatching { Uri.parse(trimmedUrl) }.getOrNull()
            val path = uri?.path?.trimEnd('/')?.lowercase().orEmpty()
            if (path.startsWith("/@") ||
                path.startsWith("/channel/") ||
                path.startsWith("/c/") ||
                path.startsWith("/user/")
            ) {
                return path
            }
        }
        val slug = channelName.trim().lowercase()
            .replace(Regex("[^a-z0-9\\u0900-\\u097f]+"), "_")
            .trim('_')
        return if (slug.isNotBlank()) "name:$slug" else ""
    }

    suspend fun toggleSubscription(
        channelName: String,
        channelUrl: String,
        avatarUrl: String
    ): Boolean {
        val cleanCandidate = channelName.trim()
            .takeUnless { it.equals("YouTube Channel", ignoreCase = true) }
            .orEmpty()
        val handleFromUrl = runCatching {
            Uri.parse(channelUrl.trim()).pathSegments.firstOrNull { it.startsWith("@") }
        }.getOrNull().orEmpty()
        val cleanName = cleanCandidate.ifBlank { handleFromUrl }.ifBlank { "YouTube Channel" }
        val normalizedUrl = sanitizeChannelUrl(channelUrl, cleanName)
        val key = normalizeChannelKey(cleanName, normalizedUrl)
        if (key.isBlank()) return false

        val existing = channelDao.getByKey(key)
        return if (existing != null) {
            channelDao.deleteByKey(key)
            false
        } else {
            channelDao.upsert(
                ChannelEntity(
                    channelKey = key,
                    channelName = cleanName,
                    channelUrl = normalizedUrl,
                    avatarUrl = avatarUrl.trim().takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty(),
                    subscribedAt = System.currentTimeMillis()
                )
            )
            true
        }
    }

    suspend fun updateChannelNameIfPlaceholder(channelKey: String, realName: String) {
        val trimmed = realName.trim()
        if (trimmed.isBlank() || trimmed.equals("YouTube Channel", ignoreCase = true)) return
        val existing = channelDao.getByKey(channelKey) ?: return
        if (existing.channelName.isBlank() ||
            existing.channelName.equals("YouTube Channel", ignoreCase = true) ||
            existing.channelName.startsWith("@")
        ) {
            channelDao.upsert(existing.copy(channelName = trimmed))
        }
    }

    suspend fun unsubscribeChannel(channelKey: String) {
        channelDao.deleteByKey(channelKey)
    }

    private fun sanitizeChannelUrl(rawUrl: String, channelName: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            val mobile = YoutubeUrlHelper.normalizeToMobileUrl(trimmed)
            val path = runCatching { Uri.parse(mobile).path.orEmpty() }.getOrDefault("")
            if (path.startsWith("/@") || path.startsWith("/channel/") || path.startsWith("/c/") || path.startsWith("/user/")) {
                return mobile
            }
        }
        val encoded = Uri.encode(channelName)
        return "https://m.youtube.com/results?search_query=$encoded"
    }

    companion object {
        private const val PREFS_NAME = "tubelite_prefs"
        private const val KEY_AD_BLOCK_ENABLED = "ad_block_enabled"
        private const val KEY_AUTO_PIP_ENABLED = "auto_pip_enabled"
        private const val KEY_BLOCKED_COUNT = "blocked_request_count"
        private const val KEY_THEME_PREFERENCE = "theme_preference"
        private const val KEY_DEFAULT_SPEED = "default_playback_speed"
        private const val KEY_AUTO_CAPTIONS = "auto_captions_enabled"
        private const val KEY_LOOP_VIDEO = "loop_video_enabled"
        private const val KEY_HIDE_SHORTS = "hide_shorts_enabled"
        private const val KEY_PLAYBACK_IN_FEEDS = "playback_in_feeds_enabled"
        private const val KEY_CLEAN_PLAYER = "clean_player_enabled"
        private const val KEY_SWIPE_REFRESH = "swipe_refresh_enabled"
        private const val KEY_KEEP_SCREEN_ON = "keep_screen_on_enabled"
        private const val KEY_PAUSE_HISTORY = "pause_history_enabled"
        private const val KEY_INCOGNITO_MODE = "incognito_mode_enabled"
        private const val KEY_PREFERRED_REGION = "preferred_region_code"
        private const val KEY_PREFERRED_DOWNLOAD_QUALITY = "preferred_download_quality"
        private const val KEY_SEARCH_HISTORY = "local_search_history"
        private const val KEY_CHANNEL_ID_CACHE = "channel_id_cache_json"
        private const val KEY_NOT_INTERESTED_PROFILE = "not_interested_profile_json"
        private const val MAX_SEARCH_HISTORY = 40
        private const val MAX_NOT_INTERESTED_VIDEOS = 300
        private const val MAX_NOT_INTERESTED_CHANNELS = 100
        private const val MAX_NOT_INTERESTED_TOPICS = 140

        private val TOPIC_STOP_WORDS = setOf(
            "the", "and", "for", "with", "from", "this", "that", "your", "you", "are", "was",
            "were", "have", "has", "had", "not", "but", "what", "when", "where", "how", "why",
            "who", "all", "new", "best", "top", "full", "video", "videos", "official", "song",
            "songs", "status", "shorts", "short", "live", "part", "episode", "vlog", "reel",
            "reels", "viral", "trending", "watch", "subscribe", "channel", "hd", "4k", "1080p",
            "720p", "2023", "2024", "2025", "2026", "2027", "hindi", "english", "urdu", "tamil",
            "telugu", "reaction", "review", "explained", "update", "today", "latest", "super",
            "mein", "main", "hai", "hain", "nahi", "nhi", "kya", "kaise", "karo", "kare",
            "karna", "aur", "par", "liye", "wala", "wali", "wale", "bhi", "toh", "yeh", "woh",
            "jab", "tab", "sab", "koi", "kuch", "dekho", "dekhna", "aaj", "kal", "abhi"
        )
        private val TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")
    }

    private fun loadSearchHistory(): List<String> {
        val raw = prefs.getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val q = arr.optString(i).trim()
                if (q.isNotBlank()) list.add(q)
            }
            list
        }.getOrDefault(emptyList())
    }

    private fun persistSearchHistory(list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        prefs.edit().putString(KEY_SEARCH_HISTORY, arr.toString()).apply()
        _searchHistory.value = list
    }

    fun addSearchQuery(query: String) {
        val settings = _appSettings.value
        if (settings.pauseHistoryEnabled || settings.incognitoModeEnabled) return
        val clean = query.trim().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return
        val next = ArrayList<String>(MAX_SEARCH_HISTORY)
        next.add(clean)
        _searchHistory.value.forEach { existing ->
            if (!existing.equals(clean, ignoreCase = true) && next.size < MAX_SEARCH_HISTORY) {
                next.add(existing)
            }
        }
        persistSearchHistory(next)
    }

    fun removeSearchQuery(query: String) {
        val next = _searchHistory.value.filterNot { it.equals(query, ignoreCase = true) }
        persistSearchHistory(next)
    }

    fun clearSearchHistory() {
        persistSearchHistory(emptyList())
    }

    fun getCachedChannelId(channelKey: String): String? {
        if (channelKey.isBlank()) return null
        val raw = prefs.getString(KEY_CHANNEL_ID_CACHE, null) ?: return null
        return runCatching {
            val obj = org.json.JSONObject(raw)
            obj.optString(channelKey).takeIf { it.startsWith("UC") }
        }.getOrNull()
    }

    fun cacheChannelId(channelKey: String, channelId: String) {
        if (channelKey.isBlank() || !channelId.startsWith("UC")) return
        val obj = runCatching {
            val raw = prefs.getString(KEY_CHANNEL_ID_CACHE, null)
            if (raw != null) org.json.JSONObject(raw) else org.json.JSONObject()
        }.getOrDefault(org.json.JSONObject())
        obj.put(channelKey, channelId)
        prefs.edit().putString(KEY_CHANNEL_ID_CACHE, obj.toString()).apply()
    }

    private fun loadNotInterestedProfile(): NotInterestedProfile {
        val raw = prefs.getString(KEY_NOT_INTERESTED_PROFILE, null) ?: return NotInterestedProfile()
        return runCatching {
            val obj = org.json.JSONObject(raw)
            val idsArr = obj.optJSONArray("videoIds")
            val videoIds = ArrayList<String>(idsArr?.length() ?: 0)
            if (idsArr != null) {
                for (i in 0 until idsArr.length()) {
                    val id = idsArr.optString(i).trim()
                    if (id.isNotBlank()) videoIds.add(id)
                }
            }
            val channels = LinkedHashMap<String, Int>()
            obj.optJSONObject("channels")?.let { chObj ->
                val keys = chObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim()
                    val v = chObj.optInt(k, 0)
                    if (k.isNotBlank() && v > 0) channels[k] = v
                }
            }
            val topics = LinkedHashMap<String, Int>()
            obj.optJSONObject("topics")?.let { tpObj ->
                val keys = tpObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next().trim()
                    val v = tpObj.optInt(k, 0)
                    if (k.isNotBlank() && v > 0) topics[k] = v
                }
            }
            NotInterestedProfile(
                videoIds = videoIds.take(MAX_NOT_INTERESTED_VIDEOS),
                channelWeights = channels,
                topicWeights = topics
            )
        }.getOrDefault(NotInterestedProfile())
    }

    private fun persistNotInterestedProfile(profile: NotInterestedProfile) {
        prefs.edit().putString(KEY_NOT_INTERESTED_PROFILE, profile.toJsonString()).apply()
        _notInterestedProfile.value = profile
    }

    fun extractTopicTokens(title: String): List<String> {
        if (title.isBlank()) return emptyList()
        val out = LinkedHashSet<String>()
        TOKEN_REGEX.findAll(title.lowercase()).forEach { match ->
            val token = match.value.trim()
            if (token.length >= 3 &&
                !token.all { it.isDigit() } &&
                token !in TOPIC_STOP_WORDS
            ) {
                out.add(token)
            }
        }
        return out.take(10)
    }

    fun markNotInterested(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ): NotInterestedUndoSnapshot? {
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return null
        val previous = _notInterestedProfile.value

        val nextIds = ArrayList<String>(MAX_NOT_INTERESTED_VIDEOS)
        nextIds.add(videoId)
        previous.videoIds.forEach { existing ->
            if (existing != videoId && nextIds.size < MAX_NOT_INTERESTED_VIDEOS) {
                nextIds.add(existing)
            }
        }

        val nextChannels = LinkedHashMap(previous.channelWeights)
        val chKey = normalizeChannelKey(channelName, channelUrl)
        val chNameNorm = channelName.trim().lowercase()
        val canonicalChannel = chKey.ifBlank { if (chNameNorm.isNotBlank()) "name:$chNameNorm" else "" }
        if (canonicalChannel.isNotBlank()) {
            val prevCount = nextChannels.remove(canonicalChannel) ?: 0
            nextChannels[canonicalChannel] = (prevCount + 1).coerceAtMost(20)
            while (nextChannels.size > MAX_NOT_INTERESTED_CHANNELS) {
                val oldestKey = nextChannels.keys.firstOrNull() ?: break
                nextChannels.remove(oldestKey)
            }
        }

        val nextTopics = LinkedHashMap(previous.topicWeights)
        extractTopicTokens(title).forEach { tok ->
            val prevWeight = nextTopics.remove(tok) ?: 0
            nextTopics[tok] = (prevWeight + 1).coerceAtMost(20)
            while (nextTopics.size > MAX_NOT_INTERESTED_TOPICS) {
                val oldestKey = nextTopics.keys.firstOrNull() ?: break
                nextTopics.remove(oldestKey)
            }
        }

        persistNotInterestedProfile(
            NotInterestedProfile(
                videoIds = nextIds,
                channelWeights = nextChannels,
                topicWeights = nextTopics
            )
        )
        return NotInterestedUndoSnapshot(videoId = videoId, previousProfile = previous)
    }

    fun restoreNotInterestedSnapshot(snapshot: NotInterestedUndoSnapshot) {
        persistNotInterestedProfile(snapshot.previousProfile)
    }
}
