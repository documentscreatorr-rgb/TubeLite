package com.example.web

import android.net.Uri

enum class AppRoute {
    HOME,
    SHORTS,
    SEARCH,
    WATCH,
    OTHER
}

object YoutubeUrlHelper {
    const val HOME_URL = "https://m.youtube.com"
    const val SHORTS_URL = "https://m.youtube.com/shorts"
    const val SEARCH_URL = "https://m.youtube.com/results?search_query="

    private val INTERNAL_HOSTS = listOf(
        "youtube.com",
        "youtu.be",
        "googlevideo.com",
        "ytimg.com",
        "ggpht.com",
        "googleusercontent.com",
        "gstatic.com"
    )

    fun isInternalUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.lowercase() ?: return false
        return INTERNAL_HOSTS.any { domain -> host == domain || host.endsWith(".$domain") }
    }

    fun normalizeToMobileUrl(url: String): String {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return HOME_URL
        val host = uri.host?.lowercase() ?: return url
        return when {
            host == "youtu.be" -> {
                val videoId = uri.lastPathSegment
                if (!videoId.isNullOrBlank()) {
                    "https://m.youtube.com/watch?v=$videoId"
                } else {
                    HOME_URL
                }
            }
            host == "www.youtube.com" || host == "youtube.com" -> {
                uri.buildUpon().authority("m.youtube.com").build().toString()
            }
            else -> url
        }
    }

    fun applyRegionParam(url: String, regionCode: String): String {
        if (regionCode.isBlank()) return url
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return url
        val host = uri.host?.lowercase() ?: return url
        if (!host.endsWith("youtube.com")) return url
        val path = uri.path.orEmpty()
        if (path != "" && path != "/" && !path.startsWith("/results")) return url
        val builder = uri.buildUpon().clearQuery()
        uri.queryParameterNames
            .filter { it != "gl" }
            .forEach { key ->
                uri.getQueryParameters(key).forEach { value ->
                    builder.appendQueryParameter(key, value)
                }
            }
        builder.appendQueryParameter("gl", regionCode)
        return builder.build().toString()
    }

    fun extractVideoId(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val host = uri.host?.lowercase() ?: return null

        if (host == "youtu.be") {
            return uri.pathSegments.firstOrNull()?.takeIf { isValidVideoId(it) }
        }

        if (host == "youtube.com" || host.endsWith(".youtube.com")) {
            val queryId = uri.getQueryParameter("v")
            if (queryId != null && isValidVideoId(queryId)) {
                return queryId
            }
            val segments = uri.pathSegments
            if (segments.size >= 2 && (segments[0] == "shorts" || segments[0] == "embed" || segments[0] == "live")) {
                return segments[1].takeIf { isValidVideoId(it) }
            }
        }
        return null
    }

    private fun isValidVideoId(id: String): Boolean {
        return id.length in 6..20 && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }
    }

    fun buildWatchUrl(videoId: String): String = "https://m.youtube.com/watch?v=$videoId"

    fun buildShareUrl(url: String): String {
        val videoId = extractVideoId(url)
        return if (videoId != null) "https://youtu.be/$videoId" else url
    }

    fun buildThumbnailUrl(videoId: String): String = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

    fun detectRoute(url: String?): AppRoute {
        if (url.isNullOrBlank()) return AppRoute.OTHER
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return AppRoute.OTHER
        val path = uri.path?.lowercase() ?: ""
        return when {
            path == "" || path == "/" -> AppRoute.HOME
            path.startsWith("/shorts") -> AppRoute.SHORTS
            path.startsWith("/results") -> AppRoute.SEARCH
            path.startsWith("/watch") || path.startsWith("/live") -> AppRoute.WATCH
            else -> AppRoute.OTHER
        }
    }

    fun isWatchableVideoUrl(url: String?): Boolean {
        val videoId = extractVideoId(url) ?: return false
        return videoId.isNotBlank()
    }
}
