package com.example.download

import android.webkit.CookieManager
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

sealed class DownloadPlan {
    abstract val qualityLabel: String

    data class MuxedStream(
        val url: String,
        val contentLength: Long,
        override val qualityLabel: String,
        val mimeType: String
    ) : DownloadPlan()

    data class AdaptiveSplit(
        val videoUrl: String,
        val videoBytes: Long,
        val audioUrl: String,
        val audioBytes: Long,
        override val qualityLabel: String,
        val isWebm: Boolean
    ) : DownloadPlan()

    data class HlsStream(
        val masterManifestUrl: String,
        val targetHeight: Int,
        override val qualityLabel: String
    ) : DownloadPlan()
}

data class StreamFormatCandidate(
    val itag: Int,
    val url: String,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val bitrate: Long,
    val contentLength: Long,
    val hasAudio: Boolean,
    val hasVideo: Boolean,
    val audioChannels: Int
)

data class ParsedPlayerStreams(
    val videoId: String,
    val title: String,
    val channelName: String,
    val durationSec: Int,
    val muxedFormats: List<StreamFormatCandidate>,
    val adaptiveVideoFormats: List<StreamFormatCandidate>,
    val adaptiveAudioFormats: List<StreamFormatCandidate>,
    val hlsManifestUrl: String?
)

data class ExtractedStreamResult(
    val videoId: String,
    val title: String,
    val channelName: String,
    val durationSec: Int,
    val userAgent: String,
    val plan: DownloadPlan,
    val parsedStreams: ParsedPlayerStreams
)

data class QualityEstimate(
    val quality: String,
    val estimatedBytes: Long,
    val available: Boolean
)

data class HlsMediaSelection(
    val videoVariantUrl: String,
    val audioPlaylistUrl: String?
)

class YoutubeStreamExtractor(
    private val client: OkHttpClient = defaultHttpClient()
) {

    data class ClientProfile(
        val label: String,
        val clientName: String,
        val clientId: String,
        val clientVersion: String,
        val userAgent: String,
        val buildPayload: (videoId: String, visitorData: String?) -> JSONObject
    )

    private data class CachedVisitorData(
        val value: String,
        val fetchedAtMs: Long
    )

    private data class CachedParsedProfile(
        val profileLabel: String,
        val userAgent: String,
        val parsed: ParsedPlayerStreams,
        val fetchedAtMs: Long
    )

    @Volatile
    private var cachedVisitorData: CachedVisitorData? = null
    private val streamCache = ConcurrentHashMap<String, CachedParsedProfile>()

    /**
     * Extracts candidate playable/downloadable stream plans in priority order across InnerTube
     * clients and watch HTML fallback. Returning multiple verified-or-plausible plans allows
     * [VideoDownloadManager] to seamlessly fail over if a CDN edge returns HTTP 403 mid-start.
     */
    fun extractCandidatePlans(
        videoId: String,
        requestedQuality: String
    ): List<ExtractedStreamResult> {
        val targetHeight = parseTargetHeight(requestedQuality)
        val candidates = ArrayList<ExtractedStreamResult>()
        val seenKeys = HashSet<String>()
        var lastError: String? = null

        // Check short-lived cache first (e.g., populated seconds earlier by quality picker)
        val cached = streamCache[videoId]
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs <= STREAM_CACHE_TTL_MS) {
            val plan = selectBestPlan(cached.parsed, targetHeight, requestedQuality)
            if (plan != null && seenKeys.add(planKey(plan))) {
                candidates.add(
                    ExtractedStreamResult(
                        videoId = videoId,
                        title = cached.parsed.title,
                        channelName = cached.parsed.channelName,
                        durationSec = cached.parsed.durationSec,
                        userAgent = cached.userAgent,
                        plan = plan,
                        parsedStreams = cached.parsed
                    )
                )
            }
        }

        val visitorData = resolveVisitorData()
        val cookies = safeReadYoutubeCookies()

        for (profile in CLIENT_PROFILES) {
            val responseJson = fetchPlayerJsonWithRetry(profile, videoId, visitorData, cookies) ?: continue
            val playability = responseJson.optJSONObject("playabilityStatus")
            val status = playability?.optString("status").orEmpty()
            if (status != "OK") {
                val reason = playability?.optString("reason").orEmpty()
                if (reason.isNotBlank()) lastError = reason
                continue
            }

            val parsed = parsePlayerResponseJson(videoId, responseJson)
            val directPlan = selectBestPlan(parsed, targetHeight, requestedQuality)
            if (directPlan != null && seenKeys.add(planKey(directPlan))) {
                if (directPlan !is DownloadPlan.HlsStream) {
                    if (probeMediaStreamAccessible(directPlan, profile.userAgent)) {
                        candidates.add(
                            ExtractedStreamResult(
                                videoId = videoId,
                                title = parsed.title,
                                channelName = parsed.channelName,
                                durationSec = parsed.durationSec,
                                userAgent = profile.userAgent,
                                plan = directPlan,
                                parsedStreams = parsed
                            )
                        )
                    } else {
                        lastError = "CDN rejected stream for ${profile.label}"
                    }
                } else {
                    candidates.add(
                        ExtractedStreamResult(
                            videoId = videoId,
                            title = parsed.title,
                            channelName = parsed.channelName,
                            durationSec = parsed.durationSec,
                            userAgent = profile.userAgent,
                            plan = directPlan,
                            parsedStreams = parsed
                        )
                    )
                }
            }

            // Always include HLS variant from this client as a backup plan if not already primary
            val hlsUrl = parsed.hlsManifestUrl
            if (!hlsUrl.isNullOrBlank()) {
                val hlsPlan = DownloadPlan.HlsStream(
                    masterManifestUrl = hlsUrl,
                    targetHeight = targetHeight,
                    qualityLabel = requestedQuality
                )
                if (seenKeys.add(planKey(hlsPlan)) && probeHlsAccessible(hlsUrl, profile.userAgent)) {
                    candidates.add(
                        ExtractedStreamResult(
                            videoId = videoId,
                            title = parsed.title,
                            channelName = parsed.channelName,
                            durationSec = parsed.durationSec,
                            userAgent = profile.userAgent,
                            plan = hlsPlan,
                            parsedStreams = parsed
                        )
                    )
                }
            }
        }

        val htmlFallback = runCatching { fetchFromWatchHtml(videoId, requestedQuality, targetHeight, cookies) }.getOrNull()
        if (htmlFallback != null && seenKeys.add(planKey(htmlFallback.plan))) {
            candidates.add(htmlFallback)
        }

        if (candidates.isEmpty()) {
            throw IOException(lastError ?: "Could not extract a downloadable stream for this video")
        }
        return candidates
    }

    fun extractStreamPlan(
        videoId: String,
        requestedQuality: String
    ): ExtractedStreamResult {
        return extractCandidatePlans(videoId, requestedQuality).first()
    }

    fun probeQualityEstimates(videoId: String): Map<String, QualityEstimate> {
        val qualities = listOf("1080p", "720p", "360p", "144p")
        val visitorData = resolveVisitorData()
        val cookies = safeReadYoutubeCookies()
        for (profile in CLIENT_PROFILES) {
            val json = fetchPlayerJsonWithRetry(profile, videoId, visitorData, cookies) ?: continue
            val status = json.optJSONObject("playabilityStatus")?.optString("status").orEmpty()
            if (status != "OK") continue
            val parsed = parsePlayerResponseJson(videoId, json)
            val result = linkedMapOf<String, QualityEstimate>()
            for (q in qualities) {
                val h = parseTargetHeight(q)
                val plan = selectBestPlan(parsed, h, q)
                val bytes = when (plan) {
                    is DownloadPlan.MuxedStream -> estimateBytesIfMissing(plan.contentLength, parsed.durationSec, 700_000L)
                    is DownloadPlan.AdaptiveSplit -> {
                        val v = estimateBytesIfMissing(plan.videoBytes, parsed.durationSec, estimatedVideoBitrate(h))
                        val a = estimateBytesIfMissing(plan.audioBytes, parsed.durationSec, 128_000L)
                        v + a
                    }
                    is DownloadPlan.HlsStream -> estimateBytesIfMissing(0L, parsed.durationSec, estimatedVideoBitrate(h) + 128_000L)
                    null -> 0L
                }
                result[q] = QualityEstimate(
                    quality = q,
                    estimatedBytes = bytes,
                    available = plan != null
                )
            }
            if (result.values.any { it.available }) {
                streamCache[videoId] = CachedParsedProfile(
                    profileLabel = profile.label,
                    userAgent = profile.userAgent,
                    parsed = parsed,
                    fetchedAtMs = System.currentTimeMillis()
                )
                return result
            }
        }
        return emptyMap()
    }

    private fun planKey(plan: DownloadPlan): String = when (plan) {
        is DownloadPlan.MuxedStream -> "mux:${plan.url.substringBefore("&expire=")}"
        is DownloadPlan.AdaptiveSplit -> "adap:${plan.videoUrl.substringBefore("&expire=")}"
        is DownloadPlan.HlsStream -> "hls:${plan.masterManifestUrl.substringBefore("&expire=")}"
    }

    private fun estimateBytesIfMissing(contentLength: Long, durationSec: Int, bitrateBps: Long): Long {
        if (contentLength > 0L) return contentLength
        if (durationSec <= 0) return 0L
        return (durationSec.toLong() * bitrateBps) / 8L
    }

    private fun estimatedVideoBitrate(height: Int): Long = when {
        height >= 1080 -> 2_600_000L
        height >= 720 -> 1_400_000L
        height >= 360 -> 500_000L
        else -> 180_000L
    }

    private fun safeReadYoutubeCookies(): String? {
        return runCatching {
            CookieManager.getInstance().getCookie("https://www.youtube.com")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun resolveVisitorData(): String? {
        val current = cachedVisitorData
        if (current != null && System.currentTimeMillis() - current.fetchedAtMs < VISITOR_TTL_MS) {
            return current.value
        }
        val fetched = runCatching { fetchVisitorDataFromEndpoint() }.getOrNull()
            ?: runCatching { fetchVisitorDataFromWatchPage() }.getOrNull()
        if (!fetched.isNullOrBlank()) {
            cachedVisitorData = CachedVisitorData(fetched, System.currentTimeMillis())
        }
        return fetched ?: current?.value
    }

    private fun fetchVisitorDataFromEndpoint(): String? {
        val payload = JSONObject().apply {
            put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", "ANDROID_VR")
                        .put("clientVersion", "1.60.19")
                        .put("hl", "en")
                        .put("gl", "US")
                )
            )
        }.toString()
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", CLIENT_PROFILES.first().userAgent)
            .header("Content-Type", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val json = JSONObject(resp.body?.string().orEmpty())
            val vd = json.optJSONObject("responseContext")?.optString("visitorData").orEmpty()
            return vd.takeIf { it.isNotBlank() }
        }
    }

    private fun fetchVisitorDataFromWatchPage(): String? {
        val req = Request.Builder()
            .url("https://m.youtube.com/")
            .header("User-Agent", MOBILE_BROWSER_UA)
            .header("Accept-Language", "en-US,en;q=0.9")
            .build()
        val html = client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string().orEmpty()
        }
        val match = Regex(""""visitorData"\s*:\s*"([^"]+)"""").find(html)
        return match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
    }

    private fun fetchPlayerJsonWithRetry(
        profile: ClientProfile,
        videoId: String,
        visitorData: String?,
        cookies: String?
    ): JSONObject? {
        repeat(2) { attempt ->
            val res = runCatching { fetchPlayerJson(profile, videoId, visitorData, cookies) }
            if (res.isSuccess) return res.getOrNull()
            if (attempt == 0) {
                runCatching { Thread.sleep(250L) }
            }
        }
        return null
    }

    private fun fetchPlayerJson(
        profile: ClientProfile,
        videoId: String,
        visitorData: String?,
        cookies: String?
    ): JSONObject {
        val bodyStr = profile.buildPayload(videoId, visitorData).toString()
        val reqBuilder = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(bodyStr.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", profile.userAgent)
            .header("Content-Type", "application/json")
            .header("Origin", "https://www.youtube.com")
            .header("X-YouTube-Client-Name", profile.clientId)
            .header("X-YouTube-Client-Version", profile.clientVersion)
        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
        }
        if (!cookies.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookies)
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("InnerTube HTTP ${resp.code}")
            val text = resp.body?.string().orEmpty()
            if (text.isBlank()) throw IOException("Empty InnerTube response")
            return JSONObject(text)
        }
    }

    private fun fetchFromWatchHtml(
        videoId: String,
        requestedQuality: String,
        targetHeight: Int,
        cookies: String?
    ): ExtractedStreamResult? {
        val reqBuilder = Request.Builder()
            .url("https://m.youtube.com/watch?v=$videoId")
            .header("User-Agent", MOBILE_BROWSER_UA)
            .header("Accept-Language", "en-US,en;q=0.9")
        if (!cookies.isNullOrBlank()) {
            reqBuilder.header("Cookie", cookies)
        }
        val html = client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return null
            resp.body?.string().orEmpty()
        }
        val marker = "ytInitialPlayerResponse = "
        val start = html.indexOf(marker)
        if (start < 0) return null
        val jsonStart = html.indexOf('{', start + marker.length)
        if (jsonStart < 0) return null
        val jsonSlice = extractBalancedJsonObject(html, jsonStart) ?: return null
        val json = JSONObject(jsonSlice)
        if (json.optJSONObject("playabilityStatus")?.optString("status") != "OK") return null
        val parsed = parsePlayerResponseJson(videoId, json)
        val plan = selectBestPlan(parsed, targetHeight, requestedQuality)
            ?: parsed.hlsManifestUrl?.let { DownloadPlan.HlsStream(it, targetHeight, requestedQuality) }
            ?: return null
        if (plan is DownloadPlan.HlsStream) {
            if (!probeHlsAccessible(plan.masterManifestUrl, MOBILE_BROWSER_UA)) return null
        } else if (!probeMediaStreamAccessible(plan, MOBILE_BROWSER_UA)) {
            return null
        }
        return ExtractedStreamResult(
            videoId = videoId,
            title = parsed.title,
            channelName = parsed.channelName,
            durationSec = parsed.durationSec,
            userAgent = MOBILE_BROWSER_UA,
            plan = plan,
            parsedStreams = parsed
        )
    }

    private fun extractBalancedJsonObject(source: String, startIndex: Int): String? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIndex until source.length) {
            val ch = source[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                if (ch == '{') depth++
                else if (ch == '}') {
                    depth--
                    if (depth == 0) {
                        return source.substring(startIndex, i + 1)
                    }
                }
            }
        }
        return null
    }

    private fun probeMediaStreamAccessible(plan: DownloadPlan, userAgent: String): Boolean {
        return when (plan) {
            is DownloadPlan.MuxedStream -> probeRangeUrl(plan.url, userAgent)
            is DownloadPlan.AdaptiveSplit ->
                probeRangeUrl(plan.videoUrl, userAgent) && probeRangeUrl(plan.audioUrl, userAgent)
            is DownloadPlan.HlsStream -> probeHlsAccessible(plan.masterManifestUrl, userAgent)
        }
    }

    private fun probeRangeUrl(url: String, userAgent: String): Boolean {
        // Test with bytes=0-1023 (or open GET fallback closing immediately) because some edge CDNs
        // reject micro 2-byte Range headers while welcoming standard streaming GETs.
        val rangeReq = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .header("Range", "bytes=0-1023")
            .build()
        val rangeOk = runCatching {
            client.newCall(rangeReq).execute().use { resp ->
                resp.code in 200..299
            }
        }.getOrDefault(false)
        if (rangeOk) return true

        val getReq = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .build()
        return runCatching {
            client.newCall(getReq).execute().use { resp ->
                resp.code in 200..299
            }
        }.getOrDefault(false)
    }

    private fun probeHlsAccessible(url: String, userAgent: String): Boolean {
        // HLS manifests must NEVER be requested with a Range header.
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                resp.isSuccessful
            }
        }.getOrDefault(false)
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MOBILE_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val STREAM_CACHE_TTL_MS = 120_000L
        private const val VISITOR_TTL_MS = 1_800_000L

        fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectionPool(ConnectionPool(8, 2, TimeUnit.MINUTES))
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .followRedirects(true)
                .build()
        }

        fun parseTargetHeight(qualityLabel: String): Int {
            return when {
                qualityLabel.contains("1080") -> 1080
                qualityLabel.contains("720") -> 720
                qualityLabel.contains("480") -> 480
                qualityLabel.contains("360") -> 360
                qualityLabel.contains("240") -> 240
                qualityLabel.contains("144") -> 144
                else -> 720
            }
        }

        fun parsePlayerResponseJson(videoId: String, root: JSONObject): ParsedPlayerStreams {
            val details = root.optJSONObject("videoDetails")
            val title = details?.optString("title").orEmpty().trim()
            val channel = details?.optString("author").orEmpty().trim()
            val durationSec = details?.optString("lengthSeconds")?.toIntOrNull()
                ?: details?.optInt("lengthSeconds", 0)
                ?: 0

            val streamingData = root.optJSONObject("streamingData")
            val muxed = mutableListOf<StreamFormatCandidate>()
            val adaptiveVideo = mutableListOf<StreamFormatCandidate>()
            val adaptiveAudio = mutableListOf<StreamFormatCandidate>()

            val formatsArr = streamingData?.optJSONArray("formats") ?: JSONArray()
            for (i in 0 until formatsArr.length()) {
                parseCandidate(formatsArr.optJSONObject(i), assumeMuxed = true)?.let { muxed.add(it) }
            }

            val adaptiveArr = streamingData?.optJSONArray("adaptiveFormats") ?: JSONArray()
            for (i in 0 until adaptiveArr.length()) {
                val cand = parseCandidate(adaptiveArr.optJSONObject(i), assumeMuxed = false) ?: continue
                if (cand.hasVideo && !cand.hasAudio) {
                    adaptiveVideo.add(cand)
                } else if (cand.hasAudio && !cand.hasVideo) {
                    adaptiveAudio.add(cand)
                }
            }

            val hlsManifest = streamingData?.optString("hlsManifestUrl")?.takeIf { it.startsWith("http") }

            return ParsedPlayerStreams(
                videoId = videoId,
                title = title,
                channelName = channel,
                durationSec = durationSec.coerceAtLeast(0),
                muxedFormats = muxed,
                adaptiveVideoFormats = adaptiveVideo,
                adaptiveAudioFormats = adaptiveAudio,
                hlsManifestUrl = hlsManifest
            )
        }

        private fun parseCandidate(obj: JSONObject?, assumeMuxed: Boolean): StreamFormatCandidate? {
            if (obj == null) return null
            val url = obj.optString("url").trim()
            if (!url.startsWith("http")) return null
            val mime = obj.optString("mimeType").trim()
            if (mime.isBlank()) return null
            val lowerMime = mime.lowercase()
            val isVideo = lowerMime.startsWith("video/")
            val isAudio = lowerMime.startsWith("audio/") || (assumeMuxed && isVideo)
            val width = obj.optInt("width", 0)
            val height = obj.optInt("height", 0)
            val bitrate = obj.optLong("bitrate", 0L)
            val contentLength = obj.optString("contentLength").toLongOrNull()
                ?: obj.optLong("contentLength", 0L)
            val audioChannels = obj.optInt("audioChannels", 0)
            return StreamFormatCandidate(
                itag = obj.optInt("itag", 0),
                url = url,
                mimeType = mime,
                width = width,
                height = height,
                bitrate = bitrate,
                contentLength = contentLength.coerceAtLeast(0L),
                hasAudio = isAudio,
                hasVideo = isVideo,
                audioChannels = audioChannels
            )
        }

        fun selectBestPlan(
            parsed: ParsedPlayerStreams,
            targetHeight: Int,
            requestedQuality: String
        ): DownloadPlan? {
            // 1. Single-file progressive muxed MP4 if it matches target resolution (e.g. 360p itag 18 or 720p itag 22)
            val mp4Muxed = parsed.muxedFormats.filter { it.mimeType.lowercase().contains("video/mp4") }
            val exactMuxed = mp4Muxed
                .filter { it.height in (targetHeight - 60)..(targetHeight + 60) }
                .maxByOrNull { it.bitrate }
            if (exactMuxed != null) {
                return DownloadPlan.MuxedStream(
                    url = exactMuxed.url,
                    contentLength = exactMuxed.contentLength,
                    qualityLabel = requestedQuality,
                    mimeType = exactMuxed.mimeType
                )
            }

            // 2. Adaptive MP4 (H.264/avc1) + M4A (AAC/mp4a) — played together via Media3 MergingMediaSource
            val mp4Videos = parsed.adaptiveVideoFormats.filter {
                val m = it.mimeType.lowercase()
                m.startsWith("video/mp4") && !m.contains("av01")
            }.ifEmpty {
                parsed.adaptiveVideoFormats.filter { it.mimeType.lowercase().startsWith("video/mp4") }
            }
            val mp4Audios = parsed.adaptiveAudioFormats.filter {
                it.mimeType.lowercase().startsWith("audio/mp4")
            }

            if (mp4Videos.isNotEmpty() && mp4Audios.isNotEmpty()) {
                val chosenVideo = pickBestVideoByHeight(mp4Videos, targetHeight)
                val chosenAudio = pickBestAudio(mp4Audios)
                if (chosenVideo != null && chosenAudio != null) {
                    return DownloadPlan.AdaptiveSplit(
                        videoUrl = chosenVideo.url,
                        videoBytes = chosenVideo.contentLength,
                        audioUrl = chosenAudio.url,
                        audioBytes = chosenAudio.contentLength,
                        qualityLabel = requestedQuality,
                        isWebm = false
                    )
                }
            }

            // 3. Adaptive WebM (VP9 + Opus) — natively supported by ExoPlayer MergingMediaSource
            val webmVideos = parsed.adaptiveVideoFormats.filter { it.mimeType.lowercase().startsWith("video/webm") }
            val webmAudios = parsed.adaptiveAudioFormats.filter { it.mimeType.lowercase().startsWith("audio/webm") }
            if (webmVideos.isNotEmpty() && webmAudios.isNotEmpty()) {
                val chosenVideo = pickBestVideoByHeight(webmVideos, targetHeight)
                val chosenAudio = pickBestAudio(webmAudios)
                if (chosenVideo != null && chosenAudio != null) {
                    return DownloadPlan.AdaptiveSplit(
                        videoUrl = chosenVideo.url,
                        videoBytes = chosenVideo.contentLength,
                        audioUrl = chosenAudio.url,
                        audioBytes = chosenAudio.contentLength,
                        qualityLabel = requestedQuality,
                        isWebm = true
                    )
                }
            }

            // 4. Fallback to any progressive muxed MP4 if available
            val anyMuxed = mp4Muxed.minByOrNull { abs(it.height - targetHeight) }
            if (anyMuxed != null) {
                return DownloadPlan.MuxedStream(
                    url = anyMuxed.url,
                    contentLength = anyMuxed.contentLength,
                    qualityLabel = "${anyMuxed.height}p",
                    mimeType = anyMuxed.mimeType
                )
            }

            // 5. Fallback to HLS manifest if present
            if (!parsed.hlsManifestUrl.isNullOrBlank()) {
                return DownloadPlan.HlsStream(
                    masterManifestUrl = parsed.hlsManifestUrl,
                    targetHeight = targetHeight,
                    qualityLabel = requestedQuality
                )
            }

            return null
        }

        private fun pickBestVideoByHeight(
            candidates: List<StreamFormatCandidate>,
            targetHeight: Int
        ): StreamFormatCandidate? {
            if (candidates.isEmpty()) return null
            val notExceeding = candidates.filter { it.height in 1..targetHeight }
            val pool = notExceeding.ifEmpty { candidates }
            return pool.sortedWith(
                compareBy<StreamFormatCandidate> { abs(it.height - targetHeight) }
                    .thenBy { if (it.mimeType.lowercase().contains("avc1")) 0 else 1 }
                    .thenByDescending { it.bitrate }
            ).firstOrNull()
        }

        private fun pickBestAudio(candidates: List<StreamFormatCandidate>): StreamFormatCandidate? {
            return candidates.sortedWith(
                compareBy<StreamFormatCandidate> { abs(it.bitrate - 132_000L) }
                    .thenByDescending { it.bitrate }
            ).firstOrNull()
        }

        fun parseHlsMasterPlaylist(masterUrl: String, manifestText: String, targetHeight: Int): HlsMediaSelection? {
            val lines = manifestText.lines().map { it.trim() }
            val audioUriByGroup = mutableMapOf<String, String>()
            val variants = mutableListOf<Triple<Int, String?, String>>()

            var i = 0
            while (i < lines.size) {
                val line = lines[i]
                if (line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO")) {
                    val groupId = extractHlsAttr(line, "GROUP-ID")
                    val uri = extractHlsAttr(line, "URI")
                    if (!groupId.isNullOrBlank() && !uri.isNullOrBlank()) {
                        audioUriByGroup.putIfAbsent(groupId, resolveUrl(masterUrl, uri))
                    }
                } else if (line.startsWith("#EXT-X-STREAM-INF:")) {
                    val res = extractHlsAttr(line, "RESOLUTION")
                    val h = res?.substringAfter('x')?.toIntOrNull() ?: 0
                    val audioGroup = extractHlsAttr(line, "AUDIO")
                    var nextIdx = i + 1
                    while (nextIdx < lines.size && (lines[nextIdx].isBlank() || lines[nextIdx].startsWith("#"))) {
                        nextIdx++
                    }
                    if (nextIdx < lines.size) {
                        val variantUrl = resolveUrl(masterUrl, lines[nextIdx])
                        variants.add(Triple(h, audioGroup, variantUrl))
                    }
                    i = nextIdx
                }
                i++
            }

            if (variants.isEmpty()) return null
            val chosen = variants.filter { it.first in 1..targetHeight }
                .ifEmpty { variants }
                .minByOrNull { abs(it.first - targetHeight) }
                ?: return null
            val audioUrl = chosen.second?.let { audioUriByGroup[it] }
            return HlsMediaSelection(
                videoVariantUrl = chosen.third,
                audioPlaylistUrl = audioUrl
            )
        }

        fun parseHlsMediaSegments(playlistUrl: String, playlistText: String): List<String> {
            val segments = mutableListOf<String>()
            for (raw in playlistText.lines()) {
                val line = raw.trim()
                if (line.startsWith("#EXT-X-MAP:")) {
                    extractHlsAttr(line, "URI")?.let { segments.add(resolveUrl(playlistUrl, it)) }
                } else if (line.isNotBlank() && !line.startsWith("#")) {
                    segments.add(resolveUrl(playlistUrl, line))
                }
            }
            return segments
        }

        private fun extractHlsAttr(line: String, key: String): String? {
            val quoted = Regex("""$key="([^"]+)"""").find(line)?.groupValues?.getOrNull(1)
            if (quoted != null) return quoted
            return Regex("""$key=([^,\s]+)""").find(line)?.groupValues?.getOrNull(1)
        }

        private fun resolveUrl(baseUrl: String, ref: String): String {
            return runCatching {
                java.net.URI(baseUrl).resolve(ref).toString()
            }.getOrDefault(ref)
        }

        private val CLIENT_PROFILES = listOf(
            ClientProfile(
                label = "ANDROID_VR",
                clientName = "ANDROID_VR",
                clientId = "28",
                clientVersion = "1.60.19",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                buildPayload = { videoId, visitorData ->
                    JSONObject().apply {
                        put("videoId", videoId)
                        put("contentCheckOk", true)
                        put("racyCheckOk", true)
                        val clientObj = JSONObject()
                            .put("clientName", "ANDROID_VR")
                            .put("clientVersion", "1.60.19")
                            .put("deviceMake", "Oculus")
                            .put("deviceModel", "Quest 3")
                            .put("androidSdkVersion", 32)
                            .put("osName", "Android")
                            .put("osVersion", "12L")
                            .put("hl", "en")
                            .put("gl", "US")
                        if (!visitorData.isNullOrBlank()) {
                            clientObj.put("visitorData", visitorData)
                        }
                        put("context", JSONObject().put("client", clientObj))
                    }
                }
            ),
            ClientProfile(
                label = "IOS",
                clientName = "IOS",
                clientId = "5",
                clientVersion = "20.10.4",
                userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
                buildPayload = { videoId, visitorData ->
                    JSONObject().apply {
                        put("videoId", videoId)
                        put("contentCheckOk", true)
                        put("racyCheckOk", true)
                        val clientObj = JSONObject()
                            .put("clientName", "IOS")
                            .put("clientVersion", "20.10.4")
                            .put("deviceMake", "Apple")
                            .put("deviceModel", "iPhone16,2")
                            .put("osName", "iPhone")
                            .put("osVersion", "18.3.2.22D82")
                            .put("hl", "en")
                            .put("gl", "US")
                        if (!visitorData.isNullOrBlank()) {
                            clientObj.put("visitorData", visitorData)
                        }
                        put("context", JSONObject().put("client", clientObj))
                    }
                }
            ),
            ClientProfile(
                label = "ANDROID",
                clientName = "ANDROID",
                clientId = "3",
                clientVersion = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 15) gzip",
                buildPayload = { videoId, visitorData ->
                    JSONObject().apply {
                        put("videoId", videoId)
                        put("contentCheckOk", true)
                        put("racyCheckOk", true)
                        val clientObj = JSONObject()
                            .put("clientName", "ANDROID")
                            .put("clientVersion", "20.10.38")
                            .put("androidSdkVersion", 35)
                            .put("osName", "Android")
                            .put("osVersion", "15")
                            .put("deviceMake", "Google")
                            .put("deviceModel", "Pixel 8")
                            .put("hl", "en")
                            .put("gl", "US")
                        if (!visitorData.isNullOrBlank()) {
                            clientObj.put("visitorData", visitorData)
                        }
                        put("context", JSONObject().put("client", clientObj))
                    }
                }
            ),
            ClientProfile(
                label = "TV_EMBED",
                clientName = "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
                clientId = "85",
                clientVersion = "2.0",
                userAgent = "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
                buildPayload = { videoId, visitorData ->
                    JSONObject().apply {
                        put("videoId", videoId)
                        put("contentCheckOk", true)
                        put("racyCheckOk", true)
                        val clientObj = JSONObject()
                            .put("clientName", "TVHTML5_SIMPLY_EMBEDDED_PLAYER")
                            .put("clientVersion", "2.0")
                            .put("hl", "en")
                            .put("gl", "US")
                        if (!visitorData.isNullOrBlank()) {
                            clientObj.put("visitorData", visitorData)
                        }
                        put(
                            "context",
                            JSONObject()
                                .put("client", clientObj)
                                .put(
                                    "thirdParty",
                                    JSONObject().put("embedUrl", "https://www.youtube.com/watch?v=$videoId")
                                )
                        )
                    }
                }
            )
        )
    }
}
