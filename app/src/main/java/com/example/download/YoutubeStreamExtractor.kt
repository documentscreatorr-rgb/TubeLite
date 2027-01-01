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
import java.net.URI
import java.net.URLDecoder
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
    val parsedStreams: ParsedPlayerStreams,
    val extraHeaders: Map<String, String> = emptyMap()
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

data class CapturedWebViewStream(
    val videoId: String,
    val itag: Int,
    val cleanUrl: String,
    val mimeType: String,
    val contentLength: Long,
    val height: Int,
    val isVideo: Boolean,
    val isAudio: Boolean,
    val isMuxed: Boolean,
    val userAgent: String,
    val origin: String?,
    val capturedAtMs: Long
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
        val includeApiKey: Boolean = true,
        val usesVisitorData: Boolean = false,
        val preferHlsFirst: Boolean = false,
        val sendOriginHeader: Boolean = false,
        val originUrl: String = "https://www.youtube.com",
        val buildPayload: (videoId: String, visitorData: String?) -> JSONObject
    )

    private data class CachedVisitorData(
        val value: String,
        val fetchedAtMs: Long
    )

    private data class CachedApiKey(
        val value: String,
        val fetchedAtMs: Long
    )

    private data class CachedParsedProfile(
        val profileLabel: String,
        val userAgent: String,
        val extraHeaders: Map<String, String>,
        val preferHlsFirst: Boolean,
        val parsed: ParsedPlayerStreams,
        val fetchedAtMs: Long
    )

    @Volatile
    private var cachedVrVisitorData: CachedVisitorData? = null
    @Volatile
    private var cachedApiKey: CachedApiKey? = null
    private val streamCache = ConcurrentHashMap<String, CachedParsedProfile>()

    /**
     * Extracts candidate playable/downloadable stream plans in priority order across InnerTube
     * clients, captured non-SABR WebView Chromium streams, and desktop watch HTML fallback.
     * Verified plans (`200 OK`) are returned first; unverified candidates are capped strictly as
     * secondary backups before WebView fallback triggers.
     */
    fun extractCandidatePlans(
        videoId: String,
        requestedQuality: String
    ): List<ExtractedStreamResult> {
        val targetHeight = parseTargetHeight(requestedQuality)
        val verified = ArrayList<ExtractedStreamResult>()
        val fallback = ArrayList<ExtractedStreamResult>()
        val seenKeys = HashSet<String>()
        var lastError: String? = null

        fun considerCandidate(candidate: ExtractedStreamResult) {
            val key = planKey(candidate.plan)
            if (!seenKeys.add(key)) return
            val accessible = probeMediaStreamAccessible(
                plan = candidate.plan,
                userAgent = candidate.userAgent,
                extraHeaders = candidate.extraHeaders
            )
            if (accessible) {
                verified.add(candidate)
            } else {
                fallback.add(candidate)
                if (lastError.isNullOrBlank()) {
                    lastError = "CDN rejected candidate stream"
                }
            }
        }

        // 1. Check short-lived quality picker cache ONLY if stream passes live CDN verification
        val cached = streamCache[videoId]
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs <= STREAM_CACHE_TTL_MS) {
            val cachedPlans = reorderPlans(
                selectCandidatePlans(cached.parsed, targetHeight, requestedQuality),
                preferHlsFirst = cached.preferHlsFirst
            )
            for (plan in cachedPlans) {
                considerCandidate(
                    ExtractedStreamResult(
                        videoId = videoId,
                        title = cached.parsed.title,
                        channelName = cached.parsed.channelName,
                        durationSec = cached.parsed.durationSec,
                        userAgent = cached.userAgent,
                        plan = plan,
                        parsedStreams = cached.parsed,
                        extraHeaders = cached.extraHeaders
                    )
                )
                if (verified.isNotEmpty()) break
            }
        }

        if (verified.isNotEmpty()) {
            selectCapturedWebViewResults(videoId, targetHeight, requestedQuality).forEach { res ->
                if (seenKeys.add(planKey(res.plan))) verified.add(res)
            }
            return verified + fallback.take(1)
        }

        // 2. Check non-SABR live Chromium-captured streams if already available from playback
        for (capturedResult in selectCapturedWebViewResults(videoId, targetHeight, requestedQuality)) {
            considerCandidate(capturedResult)
        }

        // 3. Query InnerTube clients cleanly (NO browser Cookie poisoning; use public ?key= where required)
        if (verified.size < 2) {
            val apiKey = resolveInnerTubeApiKey()
            for (profile in CLIENT_PROFILES) {
                val visitorForProfile = if (profile.usesVisitorData) resolveAndroidVrVisitorData() else null
                val responseJson = fetchPlayerJsonWithRetry(
                    profile = profile,
                    videoId = videoId,
                    visitorData = visitorForProfile,
                    apiKey = apiKey
                ) ?: continue

                val playability = responseJson.optJSONObject("playabilityStatus")
                val status = playability?.optString("status").orEmpty()
                if (status != "OK") {
                    val reason = playability?.optString("reason").orEmpty()
                    if (reason.isNotBlank()) lastError = reason
                    continue
                }

                val parsed = parsePlayerResponseJson(videoId, responseJson)
                val profileHeaders = if (profile.sendOriginHeader) {
                    mapOf("Origin" to profile.originUrl, "Referer" to "${profile.originUrl}/")
                } else {
                    emptyMap()
                }
                val profilePlans = reorderPlans(
                    selectCandidatePlans(parsed, targetHeight, requestedQuality),
                    preferHlsFirst = profile.preferHlsFirst
                )
                for (plan in profilePlans) {
                    considerCandidate(
                        ExtractedStreamResult(
                            videoId = videoId,
                            title = parsed.title,
                            channelName = parsed.channelName,
                            durationSec = parsed.durationSec,
                            userAgent = profile.userAgent,
                            plan = plan,
                            parsedStreams = parsed,
                            extraHeaders = profileHeaders
                        )
                    )
                    if (verified.size >= 2) break
                }
                if (verified.size >= 3) break
            }
        }

        // 4. Desktop watch HTML fallback (`www.youtube.com/watch` exposes full ytInitialPlayerResponse, unlike m.youtube.com)
        if (verified.isEmpty()) {
            val cookies = safeReadYoutubeCookies()
            val htmlResult = runCatching {
                fetchFromWatchHtml(videoId, requestedQuality, targetHeight, cookies)
            }.getOrNull()
            if (htmlResult != null) {
                considerCandidate(htmlResult)
            }
        }

        val combined = verified + if (verified.isEmpty()) fallback.take(MAX_FALLBACK_PLANS) else fallback.take(1)
        if (combined.isEmpty()) {
            throw IOException(lastError ?: "Could not extract a downloadable stream for this video")
        }
        return combined
    }

    fun extractStreamPlan(
        videoId: String,
        requestedQuality: String
    ): ExtractedStreamResult {
        return extractCandidatePlans(videoId, requestedQuality).first()
    }

    fun probeQualityEstimates(videoId: String): Map<String, QualityEstimate> {
        val qualities = listOf("1080p", "720p", "360p", "144p")
        val apiKey = resolveInnerTubeApiKey()
        for (profile in CLIENT_PROFILES) {
            val visitorForProfile = if (profile.usesVisitorData) resolveAndroidVrVisitorData() else null
            val json = fetchPlayerJsonWithRetry(profile, videoId, visitorForProfile, apiKey) ?: continue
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
                val profileHeaders = if (profile.sendOriginHeader) {
                    mapOf("Origin" to profile.originUrl, "Referer" to "${profile.originUrl}/")
                } else {
                    emptyMap()
                }
                streamCache[videoId] = CachedParsedProfile(
                    profileLabel = profile.label,
                    userAgent = profile.userAgent,
                    extraHeaders = profileHeaders,
                    preferHlsFirst = profile.preferHlsFirst,
                    parsed = parsed,
                    fetchedAtMs = System.currentTimeMillis()
                )
                return result
            }
        }
        return emptyMap()
    }

    private fun reorderPlans(plans: List<DownloadPlan>, preferHlsFirst: Boolean): List<DownloadPlan> {
        if (!preferHlsFirst || plans.size <= 1) return plans
        val hls = plans.filterIsInstance<DownloadPlan.HlsStream>()
        val muxed = plans.filterIsInstance<DownloadPlan.MuxedStream>()
        val rest = plans.filter { it !is DownloadPlan.HlsStream && it !is DownloadPlan.MuxedStream }
        return hls + muxed + rest
    }

    private fun planKey(plan: DownloadPlan): String = when (plan) {
        is DownloadPlan.MuxedStream -> "mux:${plan.url.substringBefore("&expire=")}" +
            ":${plan.url.substringAfter("itag=", "").substringBefore('&')}"
        is DownloadPlan.AdaptiveSplit -> "adap:${plan.videoUrl.substringBefore("&expire=")}" +
            ":${plan.videoUrl.substringAfter("itag=", "").substringBefore('&')}"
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

    private fun resolveInnerTubeApiKey(): String {
        val cached = cachedApiKey
        if (cached != null && System.currentTimeMillis() - cached.fetchedAtMs < API_KEY_TTL_MS) {
            return cached.value
        }
        val fetched = runCatching {
            val req = Request.Builder()
                .url("https://m.youtube.com/")
                .header("User-Agent", MOBILE_BROWSER_UA)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                Regex(""""INNERTUBE_API_KEY"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.getOrNull(1)
            }
        }.getOrNull()?.takeIf { it.startsWith("AIza") }

        val resolved = fetched ?: DEFAULT_INNERTUBE_API_KEY
        cachedApiKey = CachedApiKey(resolved, System.currentTimeMillis())
        return resolved
    }

    private fun resolveAndroidVrVisitorData(): String? {
        val current = cachedVrVisitorData
        if (current != null && System.currentTimeMillis() - current.fetchedAtMs < VISITOR_TTL_MS) {
            return current.value
        }
        val fetched = runCatching { fetchVisitorDataFromEndpoint() }.getOrNull()
        if (!fetched.isNullOrBlank()) {
            cachedVrVisitorData = CachedVisitorData(fetched, System.currentTimeMillis())
        }
        return fetched ?: current?.value
    }

    private fun fetchVisitorDataFromEndpoint(): String? {
        val vrProfile = CLIENT_PROFILES.first()
        val payload = JSONObject().apply {
            put(
                "context",
                JSONObject().put(
                    "client",
                    JSONObject()
                        .put("clientName", vrProfile.clientName)
                        .put("clientVersion", vrProfile.clientVersion)
                        .put("deviceMake", "Oculus")
                        .put("deviceModel", "Quest 3")
                        .put("androidSdkVersion", 32)
                        .put("osName", "Android")
                        .put("osVersion", "12L")
                        .put("hl", "en")
                        .put("gl", "US")
                )
            )
        }.toString()
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", vrProfile.userAgent)
            .header("Content-Type", "application/json")
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val json = JSONObject(resp.body?.string().orEmpty())
            val vd = json.optJSONObject("responseContext")?.optString("visitorData").orEmpty()
            return vd.takeIf { it.isNotBlank() }
        }
    }

    private fun fetchPlayerJsonWithRetry(
        profile: ClientProfile,
        videoId: String,
        visitorData: String?,
        apiKey: String
    ): JSONObject? {
        repeat(2) { attempt ->
            val res = runCatching { fetchPlayerJson(profile, videoId, visitorData, apiKey) }
            if (res.isSuccess) return res.getOrNull()
            if (attempt == 0) {
                runCatching { Thread.sleep(200L) }
            }
        }
        return null
    }

    private fun fetchPlayerJson(
        profile: ClientProfile,
        videoId: String,
        visitorData: String?,
        apiKey: String
    ): JSONObject {
        val bodyStr = profile.buildPayload(videoId, visitorData).toString()
        val url = if (profile.includeApiKey && apiKey.isNotBlank()) {
            "https://www.youtube.com/youtubei/v1/player?key=$apiKey&prettyPrint=false"
        } else {
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
        }
        val reqBuilder = Request.Builder()
            .url(url)
            .post(bodyStr.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", profile.userAgent)
            .header("Content-Type", "application/json")
            .header("X-YouTube-Client-Name", profile.clientId)
            .header("X-YouTube-Client-Version", profile.clientVersion)
        if (profile.sendOriginHeader) {
            reqBuilder.header("Origin", profile.originUrl)
            reqBuilder.header("Referer", "${profile.originUrl}/")
        }
        if (!visitorData.isNullOrBlank()) {
            reqBuilder.header("X-Goog-Visitor-Id", visitorData)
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
            .url("https://www.youtube.com/watch?v=$videoId")
            .header("User-Agent", DESKTOP_BROWSER_UA)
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
        val plan = selectCandidatePlans(parsed, targetHeight, requestedQuality).firstOrNull() ?: return null
        return ExtractedStreamResult(
            videoId = videoId,
            title = parsed.title,
            channelName = parsed.channelName,
            durationSec = parsed.durationSec,
            userAgent = DESKTOP_BROWSER_UA,
            plan = plan,
            parsedStreams = parsed,
            extraHeaders = mapOf("Origin" to "https://www.youtube.com", "Referer" to "https://www.youtube.com/")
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

    private fun probeMediaStreamAccessible(
        plan: DownloadPlan,
        userAgent: String,
        extraHeaders: Map<String, String> = emptyMap()
    ): Boolean {
        return when (plan) {
            is DownloadPlan.MuxedStream -> probeGetUrl(plan.url, userAgent, extraHeaders)
            is DownloadPlan.AdaptiveSplit ->
                probeGetUrl(plan.audioUrl, userAgent, extraHeaders) &&
                    probeGetUrl(plan.videoUrl, userAgent, extraHeaders)
            is DownloadPlan.HlsStream -> probeGetUrl(plan.masterManifestUrl, userAgent, extraHeaders)
        }
    }

    private fun probeGetUrl(
        url: String,
        userAgent: String,
        extraHeaders: Map<String, String>
    ): Boolean {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", userAgent)
        extraHeaders.forEach { (k, v) -> builder.header(k, v) }
        return runCatching {
            client.newCall(builder.build()).execute().use { resp ->
                resp.code in 200..299
            }
        }.getOrDefault(false)
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MOBILE_BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val DESKTOP_BROWSER_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val DEFAULT_INNERTUBE_API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
        private const val STREAM_CACHE_TTL_MS = 120_000L
        private const val VISITOR_TTL_MS = 1_800_000L
        private const val API_KEY_TTL_MS = 3_600_000L
        private const val WEBVIEW_STREAM_TTL_MS = 7_200_000L
        private const val MAX_FALLBACK_PLANS = 2
        private val TRANSIENT_PLAYBACK_PARAMS = setOf(
            "range", "rn", "rbuf", "ump", "srfvp", "alr", "cpn", "cver", "ptk", "pltype", "r"
        )
        private val MUXED_ITAGS = setOf(18, 22, 37, 38, 43, 59, 78)

        private data class VideoMetaSnapshot(
            val title: String,
            val channelName: String,
            val durationSec: Int
        )

        private val capturedStreamsByVideo = ConcurrentHashMap<String, ConcurrentHashMap<Int, CapturedWebViewStream>>()
        private val capturedMetaByVideo = ConcurrentHashMap<String, VideoMetaSnapshot>()

        fun recordWebViewVideoMeta(
            videoId: String?,
            title: String,
            channelName: String,
            durationSec: Int
        ) {
            if (videoId.isNullOrBlank()) return
            val prev = capturedMetaByVideo[videoId]
            capturedMetaByVideo[videoId] = VideoMetaSnapshot(
                title = title.ifBlank { prev?.title.orEmpty() },
                channelName = channelName.ifBlank { prev?.channelName.orEmpty() },
                durationSec = if (durationSec > 0) durationSec else (prev?.durationSec ?: 0)
            )
        }

        fun recordWebViewInterceptedStream(
            activeVideoId: String?,
            rawUrl: String,
            userAgent: String,
            refererHeader: String? = null,
            originHeader: String? = null
        ) {
            if (!rawUrl.contains("googlevideo.com/videoplayback")) return
            val resolvedVideoId = extractVideoIdFromUrlOrReferer(rawUrl, refererHeader)
                ?: activeVideoId?.takeIf { it.isNotBlank() }
                ?: return
            val parsed = parseCapturedWebViewUrl(resolvedVideoId, rawUrl, userAgent, originHeader) ?: return
            if (capturedStreamsByVideo.size > 16 && !capturedStreamsByVideo.containsKey(resolvedVideoId)) {
                val oldestKey = capturedStreamsByVideo.keys.firstOrNull()
                if (oldestKey != null) capturedStreamsByVideo.remove(oldestKey)
            }
            val map = capturedStreamsByVideo.getOrPut(resolvedVideoId) { ConcurrentHashMap() }
            map[parsed.itag] = parsed
        }

        fun parseCapturedWebViewUrl(
            videoId: String,
            rawUrl: String,
            userAgent: String,
            originHeader: String? = null
        ): CapturedWebViewStream? {
            val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
            val rawQuery = uri.rawQuery ?: return null
            val pairs = rawQuery.split('&').mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) return@mapNotNull null
                part.substring(0, eq) to part.substring(eq + 1)
            }
            if (pairs.isEmpty()) return null

            val paramsMap = linkedMapOf<String, String>()
            for ((k, v) in pairs) {
                paramsMap[k] = v
            }
            // Reject live/OTF numbered fragments (sq=) and YouTube SABR/UMP server-ABR URLs
            // (aitags=/sabr=) because non-UMP GET requests to SABR endpoints always return HTTP 403.
            if (paramsMap.containsKey("sq") || paramsMap.containsKey("aitags") || paramsMap.containsKey("sabr")) {
                return null
            }
            val source = paramsMap["source"]?.let { safeDecode(it) }.orEmpty()
            if (source.equals("yt_otf", ignoreCase = true) || source.equals("yt_live_broadcast", ignoreCase = true)) {
                return null
            }

            val itag = paramsMap["itag"]?.toIntOrNull() ?: return null
            val mime = paramsMap["mime"]?.let { safeDecode(it) }?.lowercase().orEmpty()
            if (!mime.startsWith("video/") && !mime.startsWith("audio/")) return null

            val isMuxed = itag in MUXED_ITAGS
            val clen = paramsMap["clen"]?.toLongOrNull() ?: 0L
            if (!isMuxed && clen <= 0L) return null

            val sparams = paramsMap["sparams"]?.let { safeDecode(it) }
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
                ?: emptySet()

            val cleanedQuery = pairs.filter { (key, _) ->
                key in sparams || key !in TRANSIENT_PLAYBACK_PARAMS
            }.joinToString("&") { (k, v) -> "$k=$v" }

            val cleanUrl = buildString {
                append(uri.scheme ?: "https")
                append("://")
                append(uri.rawAuthority ?: return null)
                append(uri.rawPath ?: "/videoplayback")
                if (cleanedQuery.isNotBlank()) {
                    append('?')
                    append(cleanedQuery)
                }
            }

            val isVideo = mime.startsWith("video/")
            val isAudio = mime.startsWith("audio/") || isMuxed
            val height = inferHeightFromItag(itag)

            return CapturedWebViewStream(
                videoId = videoId,
                itag = itag,
                cleanUrl = cleanUrl,
                mimeType = mime,
                contentLength = clen,
                height = height,
                isVideo = isVideo,
                isAudio = isAudio,
                isMuxed = isMuxed,
                userAgent = userAgent,
                origin = originHeader?.takeIf { it.startsWith("http") } ?: "https://m.youtube.com",
                capturedAtMs = System.currentTimeMillis()
            )
        }

        private fun selectCapturedWebViewResults(
            videoId: String,
            targetHeight: Int,
            requestedQuality: String
        ): List<ExtractedStreamResult> {
            val map = capturedStreamsByVideo[videoId] ?: return emptyList()
            val now = System.currentTimeMillis()
            val fresh = map.values.filter { now - it.capturedAtMs <= WEBVIEW_STREAM_TTL_MS }
            if (fresh.isEmpty()) return emptyList()

            val muxed = fresh.filter { it.isMuxed }.map {
                StreamFormatCandidate(
                    itag = it.itag,
                    url = it.cleanUrl,
                    mimeType = it.mimeType,
                    width = 0,
                    height = it.height,
                    bitrate = 0L,
                    contentLength = it.contentLength,
                    hasAudio = true,
                    hasVideo = true,
                    audioChannels = 2
                )
            }
            val adapVideo = fresh.filter { !it.isMuxed && it.isVideo }.map {
                StreamFormatCandidate(
                    itag = it.itag,
                    url = it.cleanUrl,
                    mimeType = it.mimeType,
                    width = 0,
                    height = it.height,
                    bitrate = 0L,
                    contentLength = it.contentLength,
                    hasAudio = false,
                    hasVideo = true,
                    audioChannels = 0
                )
            }
            val adapAudio = fresh.filter { !it.isMuxed && it.isAudio }.map {
                StreamFormatCandidate(
                    itag = it.itag,
                    url = it.cleanUrl,
                    mimeType = it.mimeType,
                    width = 0,
                    height = 0,
                    bitrate = if (it.itag == 140 || it.itag == 251) 128_000L else 64_000L,
                    contentLength = it.contentLength,
                    hasAudio = true,
                    hasVideo = false,
                    audioChannels = 2
                )
            }

            val meta = capturedMetaByVideo[videoId]
            val parsed = ParsedPlayerStreams(
                videoId = videoId,
                title = meta?.title.orEmpty(),
                channelName = meta?.channelName.orEmpty(),
                durationSec = meta?.durationSec ?: 0,
                muxedFormats = muxed,
                adaptiveVideoFormats = adapVideo,
                adaptiveAudioFormats = adapAudio,
                hlsManifestUrl = null
            )

            val newestEntry = fresh.maxByOrNull { it.capturedAtMs } ?: return emptyList()
            val origin = newestEntry.origin ?: "https://m.youtube.com"
            val headers = buildMap {
                put("Origin", origin)
                put("Referer", "$origin/")
                val cookie = runCatching {
                    CookieManager.getInstance().getCookie(origin)?.takeIf { it.isNotBlank() }
                }.getOrNull()
                if (!cookie.isNullOrBlank()) {
                    put("Cookie", cookie)
                }
            }

            return selectCandidatePlans(parsed, targetHeight, requestedQuality).map { plan ->
                ExtractedStreamResult(
                    videoId = videoId,
                    title = parsed.title,
                    channelName = parsed.channelName,
                    durationSec = parsed.durationSec,
                    userAgent = newestEntry.userAgent,
                    plan = plan,
                    parsedStreams = parsed,
                    extraHeaders = headers
                )
            }
        }

        private fun extractVideoIdFromUrlOrReferer(rawUrl: String, referer: String?): String? {
            if (!referer.isNullOrBlank()) {
                val match = Regex("""[?&]v=([a-zA-Z0-9_-]{11})""").find(referer)
                    ?: Regex("""/(?:shorts|embed)/([a-zA-Z0-9_-]{11})""").find(referer)
                if (match != null) return match.groupValues[1]
            }
            val urlDocId = Regex("""[?&]docid=([a-zA-Z0-9_-]{11})""").find(rawUrl)
            return urlDocId?.groupValues?.getOrNull(1)
        }

        private fun safeDecode(value: String): String {
            return runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
        }

        private fun inferHeightFromItag(itag: Int): Int = when (itag) {
            160, 278, 394 -> 144
            133, 242, 395 -> 240
            18, 134, 243, 396 -> 360
            59, 78, 135, 244, 397 -> 480
            22, 136, 247, 298, 302, 398 -> 720
            37, 137, 248, 299, 303, 399 -> 1080
            else -> 360
        }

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

        fun selectCandidatePlans(
            parsed: ParsedPlayerStreams,
            targetHeight: Int,
            requestedQuality: String
        ): List<DownloadPlan> {
            val plans = mutableListOf<DownloadPlan>()
            val seenTypes = HashSet<String>()

            fun addPlan(tag: String, plan: DownloadPlan) {
                if (seenTypes.add(tag)) plans.add(plan)
            }

            // 1. Exact-resolution progressive muxed MP4
            val mp4Muxed = parsed.muxedFormats.filter { it.mimeType.lowercase().contains("video/mp4") }
            val exactMuxed = mp4Muxed
                .filter { it.height in (targetHeight - 60)..(targetHeight + 60) }
                .maxByOrNull { it.bitrate }
            if (exactMuxed != null) {
                addPlan(
                    "mux:${exactMuxed.url}",
                    DownloadPlan.MuxedStream(
                        url = exactMuxed.url,
                        contentLength = exactMuxed.contentLength,
                        qualityLabel = requestedQuality,
                        mimeType = exactMuxed.mimeType
                    )
                )
            }

            // 2. Adaptive MP4 (H.264/avc1) + M4A (AAC/mp4a)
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
                    addPlan(
                        "adap_mp4:${chosenVideo.url}",
                        DownloadPlan.AdaptiveSplit(
                            videoUrl = chosenVideo.url,
                            videoBytes = chosenVideo.contentLength,
                            audioUrl = chosenAudio.url,
                            audioBytes = chosenAudio.contentLength,
                            qualityLabel = requestedQuality,
                            isWebm = false
                        )
                    )
                }
            }

            // 3. Adaptive WebM (VP9 + Opus)
            val webmVideos = parsed.adaptiveVideoFormats.filter { it.mimeType.lowercase().startsWith("video/webm") }
            val webmAudios = parsed.adaptiveAudioFormats.filter { it.mimeType.lowercase().startsWith("audio/webm") }
            if (webmVideos.isNotEmpty() && webmAudios.isNotEmpty()) {
                val chosenVideo = pickBestVideoByHeight(webmVideos, targetHeight)
                val chosenAudio = pickBestAudio(webmAudios)
                if (chosenVideo != null && chosenAudio != null) {
                    addPlan(
                        "adap_webm:${chosenVideo.url}",
                        DownloadPlan.AdaptiveSplit(
                            videoUrl = chosenVideo.url,
                            videoBytes = chosenVideo.contentLength,
                            audioUrl = chosenAudio.url,
                            audioBytes = chosenAudio.contentLength,
                            qualityLabel = requestedQuality,
                            isWebm = true
                        )
                    )
                }
            }

            // 4. Fallback to any progressive muxed MP4 (e.g. itag 18 360p)
            val anyMuxed = mp4Muxed.minByOrNull { abs(it.height - targetHeight) }
            if (anyMuxed != null) {
                addPlan(
                    "mux:${anyMuxed.url}",
                    DownloadPlan.MuxedStream(
                        url = anyMuxed.url,
                        contentLength = anyMuxed.contentLength,
                        qualityLabel = if (anyMuxed.height > 0) "${anyMuxed.height}p" else requestedQuality,
                        mimeType = anyMuxed.mimeType
                    )
                )
            }

            // 5. Fallback to HLS manifest if present
            if (!parsed.hlsManifestUrl.isNullOrBlank()) {
                addPlan(
                    "hls:${parsed.hlsManifestUrl}",
                    DownloadPlan.HlsStream(
                        masterManifestUrl = parsed.hlsManifestUrl,
                        targetHeight = targetHeight,
                        qualityLabel = requestedQuality
                    )
                )
            }

            return plans
        }

        fun selectBestPlan(
            parsed: ParsedPlayerStreams,
            targetHeight: Int,
            requestedQuality: String
        ): DownloadPlan? {
            return selectCandidatePlans(parsed, targetHeight, requestedQuality).firstOrNull()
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
                URI(baseUrl).resolve(ref).toString()
            }.getOrDefault(ref)
        }

        private val CLIENT_PROFILES = listOf(
            ClientProfile(
                label = "ANDROID_VR_CLEAN",
                clientName = "ANDROID_VR",
                clientId = "28",
                clientVersion = "1.61.48",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.61.48 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                includeApiKey = true,
                usesVisitorData = false,
                buildPayload = { videoId, _ ->
                    JSONObject().apply {
                        put("videoId", videoId)
                        put("contentCheckOk", true)
                        put("racyCheckOk", true)
                        val clientObj = JSONObject()
                            .put("clientName", "ANDROID_VR")
                            .put("clientVersion", "1.61.48")
                            .put("deviceMake", "Oculus")
                            .put("deviceModel", "Quest 3")
                            .put("androidSdkVersion", 32)
                            .put("osName", "Android")
                            .put("osVersion", "12L")
                            .put("hl", "en")
                            .put("gl", "US")
                        put("context", JSONObject().put("client", clientObj))
                    }
                }
            ),
            ClientProfile(
                label = "ANDROID_VR_VD",
                clientName = "ANDROID_VR",
                clientId = "28",
                clientVersion = "1.60.19",
                userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
                includeApiKey = true,
                usesVisitorData = true,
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
                label = "ANDROID",
                clientName = "ANDROID",
                clientId = "3",
                clientVersion = "20.10.38",
                userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 15) gzip",
                includeApiKey = true,
                usesVisitorData = false,
                buildPayload = { videoId, _ ->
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
                includeApiKey = true,
                usesVisitorData = false,
                preferHlsFirst = true,
                buildPayload = { videoId, _ ->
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
                        put("context", JSONObject().put("client", clientObj))
                    }
                }
            )
        )
    }
}
