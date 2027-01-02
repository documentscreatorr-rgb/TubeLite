package com.example.ui.subscriptions

import com.example.data.local.ChannelEntity
import com.example.data.repository.LibraryRepository
import com.example.web.YoutubeUrlHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

data class SubscriptionVideoItem(
    val videoId: String,
    val title: String,
    val channelName: String,
    val channelKey: String,
    val channelUrl: String,
    val channelAvatarUrl: String,
    val url: String,
    val thumbnailUrl: String,
    val publishedAtMillis: Long,
    val isShort: Boolean
)

/**
 * Fetches real latest uploads from subscribed YouTube channels using YouTube's public
 * Atom/RSS feed (`https://www.youtube.com/feeds/videos.xml?channel_id=UC...`).
 * Requires no API key and no sign-in.
 */
object SubscriptionFeedFetcher {

    private const val CONNECT_TIMEOUT_MS = 6000
    private const val READ_TIMEOUT_MS = 7000
    private const val MAX_ITEMS_PER_CHANNEL = 12
    private const val MAX_CHANNELS = 25

    private val CHANNEL_ID_FROM_URL_REGEX = Regex("/channel/(UC[a-zA-Z0-9_-]{20,})")
    private val EXTERNAL_ID_PATTERNS = listOf(
        Regex("\"externalId\"\\s*:\\s*\"(UC[a-zA-Z0-9_-]{20,})\""),
        Regex("\"channelId\"\\s*:\\s*\"(UC[a-zA-Z0-9_-]{20,})\""),
        Regex("itemprop=\"(?:channelId|identifier)\"\\s+content=\"(UC[a-zA-Z0-9_-]{20,})\""),
        Regex("channel_id=(UC[a-zA-Z0-9_-]{20,})"),
        Regex("https://www\\.youtube\\.com/channel/(UC[a-zA-Z0-9_-]{20,})")
    )

    private const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    suspend fun fetchFeed(
        channels: List<ChannelEntity>,
        repository: LibraryRepository
    ): List<SubscriptionVideoItem> = withContext(Dispatchers.IO) {
        if (channels.isEmpty()) return@withContext emptyList()
        val limited = channels.take(MAX_CHANNELS)
        coroutineScope {
            limited.map { channel ->
                async {
                    runCatching { fetchChannelFeed(channel, repository) }.getOrDefault(emptyList())
                }
            }.awaitAll()
        }.flatten()
            .distinctBy { it.videoId }
            .sortedByDescending { it.publishedAtMillis }
    }

    private suspend fun fetchChannelFeed(
        channel: ChannelEntity,
        repository: LibraryRepository
    ): List<SubscriptionVideoItem> {
        val channelId = resolveChannelId(channel, repository) ?: return emptyList()
        val feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"
        val xml = httpGet(feedUrl) ?: return emptyList()
        val items = parseAtomFeed(xml, channel)
        val resolvedName = items.firstOrNull()?.channelName.orEmpty()
        if (resolvedName.isNotBlank() && !resolvedName.equals("YouTube Channel", ignoreCase = true)) {
            runCatching { repository.updateChannelNameIfPlaceholder(channel.channelKey, resolvedName) }
        }
        return items
    }

    private fun resolveChannelId(
        channel: ChannelEntity,
        repository: LibraryRepository
    ): String? {
        // 1. Extract directly if URL already has /channel/UC...
        CHANNEL_ID_FROM_URL_REGEX.find(channel.channelUrl)?.groupValues?.getOrNull(1)?.let { id ->
            repository.cacheChannelId(channel.channelKey, id)
            return id
        }
        // 2. Check local cache
        repository.getCachedChannelId(channel.channelKey)?.let { return it }

        // 3. Skip fallback search URLs (cannot resolve directly to a single channel RSS)
        val url = channel.channelUrl.trim()
        if (url.isBlank() || url.contains("/results?")) return null

        // 4. Normalize to www.youtube.com for reliable HTML metadata
        val desktopUrl = url
            .replace("://m.youtube.com/", "://www.youtube.com/")
            .replace("://music.youtube.com/", "://www.youtube.com/")
        if (!desktopUrl.startsWith("https://www.youtube.com/") &&
            !desktopUrl.startsWith("http://www.youtube.com/")
        ) {
            return null
        }

        val html = httpGet(desktopUrl) ?: return null
        for (pattern in EXTERNAL_ID_PATTERNS) {
            val match = pattern.find(html)?.groupValues?.getOrNull(1)
            if (!match.isNullOrBlank()) {
                repository.cacheChannelId(channel.channelKey, match)
                return match
            }
        }
        return null
    }

    private fun parseAtomFeed(xml: String, channel: ChannelEntity): List<SubscriptionVideoItem> {
        val items = ArrayList<SubscriptionVideoItem>()
        val factory = XmlPullParserFactory.newInstance().apply {
            isNamespaceAware = false
        }
        val parser = factory.newPullParser()
        parser.setInput(StringReader(xml))

        var inEntry = false
        var currentTag = ""
        var inAuthor = false

        var videoId = ""
        var title = ""
        var authorName = ""
        var published = ""
        var linkHref = ""
        var thumbnailUrl = ""

        var eventType = parser.eventType
        while (eventType != XmlPullParser.END_DOCUMENT && items.size < MAX_ITEMS_PER_CHANNEL) {
            when (eventType) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name.orEmpty()
                    currentTag = name
                    when (name) {
                        "entry" -> {
                            inEntry = true
                            inAuthor = false
                            videoId = ""
                            title = ""
                            authorName = ""
                            published = ""
                            linkHref = ""
                            thumbnailUrl = ""
                        }
                        "author" -> if (inEntry) inAuthor = true
                        "link" -> if (inEntry) {
                            val href = parser.getAttributeValue(null, "href").orEmpty()
                            if (href.isNotBlank()) linkHref = href
                        }
                        "media:thumbnail" -> if (inEntry) {
                            val url = parser.getAttributeValue(null, "url").orEmpty()
                            if (url.startsWith("https://") || url.startsWith("http://")) {
                                thumbnailUrl = url
                            }
                        }
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inEntry) {
                        val text = parser.text.orEmpty()
                        if (text.isNotBlank()) {
                            when {
                                currentTag == "yt:videoId" -> videoId += text
                                currentTag == "title" && !inAuthor -> title += text
                                currentTag == "name" && inAuthor -> authorName += text
                                currentTag == "published" -> published += text
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name.orEmpty()
                    if (name == "author" && inEntry) {
                        inAuthor = false
                    } else if (name == "entry" && inEntry) {
                        inEntry = false
                        val cleanId = videoId.trim()
                        if (cleanId.isNotBlank()) {
                            val isShort = linkHref.contains("/shorts/", ignoreCase = true)
                            val watchUrl = if (isShort) {
                                "https://m.youtube.com/shorts/$cleanId"
                            } else {
                                YoutubeUrlHelper.buildWatchUrl(cleanId)
                            }
                            val resolvedThumb = thumbnailUrl.ifBlank {
                                YoutubeUrlHelper.buildThumbnailUrl(cleanId)
                            }
                            val resolvedChannelName = authorName.trim()
                                .takeIf {
                                    it.isNotBlank() && (
                                        channel.channelName.isBlank() ||
                                            channel.channelName.equals("YouTube Channel", ignoreCase = true) ||
                                            channel.channelName.startsWith("@")
                                        )
                                } ?: channel.channelName.ifBlank { authorName.trim() }
                            items.add(
                                SubscriptionVideoItem(
                                    videoId = cleanId,
                                    title = title.trim().ifBlank { "YouTube Video" },
                                    channelName = resolvedChannelName,
                                    channelKey = channel.channelKey,
                                    channelUrl = channel.channelUrl,
                                    channelAvatarUrl = channel.avatarUrl,
                                    url = watchUrl,
                                    thumbnailUrl = resolvedThumb,
                                    publishedAtMillis = parseIsoDate(published.trim()),
                                    isShort = isShort
                                )
                            )
                        }
                    }
                    currentTag = ""
                }
            }
            eventType = parser.next()
        }
        return items
    }

    private fun parseIsoDate(raw: String): Long {
        if (raw.isBlank()) return 0L
        // Normalize trailing Z or colon in offset (+00:00 -> +0000) for API 24 compatibility
        val normalized = raw
            .replace(Regex("Z$"), "+0000")
            .replace(Regex("([+-]\\d{2}):(\\d{2})$"), "$1$2")
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ"
        )
        for (pattern in patterns) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = runCatching { sdf.parse(normalized)?.time }.getOrNull()
            if (parsed != null) return parsed
        }
        return 0L
    }

    private fun httpGet(urlString: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlString)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", DESKTOP_USER_AGENT)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readText()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
