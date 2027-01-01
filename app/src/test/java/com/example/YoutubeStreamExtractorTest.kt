package com.example

import com.example.download.DownloadPlan
import com.example.download.YoutubeStreamExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class YoutubeStreamExtractorTest {

    @Test
    fun `selectBestPlan picks AdaptiveSplit H264 plus M4A for 1080p and progressive MP4 for 360p`() {
        val sampleJson = JSONObject().apply {
            put(
                "videoDetails",
                JSONObject()
                    .put("title", "Sample Offline Test Video")
                    .put("author", "Test Creator")
                    .put("lengthSeconds", "185")
            )
            put(
                "streamingData",
                JSONObject()
                    .put(
                        "formats",
                        JSONArray().put(
                            JSONObject()
                                .put("itag", 18)
                                .put("url", "https://cdn.example.com/muxed_360.mp4")
                                .put("mimeType", "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"")
                                .put("width", 640)
                                .put("height", 360)
                                .put("bitrate", 650000)
                                .put("contentLength", "15000000")
                        )
                    )
                    .put(
                        "adaptiveFormats",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("itag", 137)
                                    .put("url", "https://cdn.example.com/video_1080.mp4")
                                    .put("mimeType", "video/mp4; codecs=\"avc1.640028\"")
                                    .put("width", 1920)
                                    .put("height", 1080)
                                    .put("bitrate", 2800000)
                                    .put("contentLength", "55000000")
                            )
                            .put(
                                JSONObject()
                                    .put("itag", 136)
                                    .put("url", "https://cdn.example.com/video_720.mp4")
                                    .put("mimeType", "video/mp4; codecs=\"avc1.4d401f\"")
                                    .put("width", 1280)
                                    .put("height", 720)
                                    .put("bitrate", 1400000)
                                    .put("contentLength", "28000000")
                            )
                            .put(
                                JSONObject()
                                    .put("itag", 140)
                                    .put("url", "https://cdn.example.com/audio_128.m4a")
                                    .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                                    .put("bitrate", 130000)
                                    .put("contentLength", "3000000")
                            )
                    )
            )
        }

        val parsed = YoutubeStreamExtractor.parsePlayerResponseJson("dQw4w9WgXcQ", sampleJson)
        assertEquals("Sample Offline Test Video", parsed.title)
        assertEquals("Test Creator", parsed.channelName)
        assertEquals(185, parsed.durationSec)

        val hd1080 = YoutubeStreamExtractor.selectBestPlan(parsed, 1080, "1080p")
        assertTrue(hd1080 is DownloadPlan.AdaptiveSplit)
        hd1080 as DownloadPlan.AdaptiveSplit
        assertEquals("https://cdn.example.com/video_1080.mp4", hd1080.videoUrl)
        assertEquals("https://cdn.example.com/audio_128.m4a", hd1080.audioUrl)
        assertEquals(false, hd1080.isWebm)

        val hd720 = YoutubeStreamExtractor.selectBestPlan(parsed, 720, "720p")
        assertTrue(hd720 is DownloadPlan.AdaptiveSplit)
        assertEquals("https://cdn.example.com/video_720.mp4", (hd720 as DownloadPlan.AdaptiveSplit).videoUrl)

        val sd360 = YoutubeStreamExtractor.selectBestPlan(parsed, 360, "360p")
        assertTrue(sd360 is DownloadPlan.MuxedStream)
        assertEquals("https://cdn.example.com/muxed_360.mp4", (sd360 as DownloadPlan.MuxedStream).url)
    }

    @Test
    fun `parseHlsMasterPlaylist and parseHlsMediaSegments select closest resolution and resolve relative URLs`() {
        val masterUrl = "https://manifest.example.com/api/manifest/hls_playlist/index.m3u8"
        val masterText = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud_low",URI="/audio/low.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360,AUDIO="aud_low"
            /video/360p.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1280x720,AUDIO="aud_low"
            /video/720p.m3u8
        """.trimIndent()

        val selected = YoutubeStreamExtractor.parseHlsMasterPlaylist(masterUrl, masterText, targetHeight = 720)
        assertNotNull(selected)
        assertEquals("https://manifest.example.com/video/720p.m3u8", selected!!.videoVariantUrl)
        assertEquals("https://manifest.example.com/audio/low.m3u8", selected.audioPlaylistUrl)

        val mediaText = """
            #EXTM3U
            #EXT-X-TARGETDURATION:5
            #EXTINF:5.0,
            seg_0001.ts
            #EXTINF:5.0,
            https://cdn.example.com/seg_0002.ts
        """.trimIndent()
        val segments = YoutubeStreamExtractor.parseHlsMediaSegments(selected.videoVariantUrl, mediaText)
        assertEquals(
            listOf(
                "https://manifest.example.com/video/seg_0001.ts",
                "https://cdn.example.com/seg_0002.ts"
            ),
            segments
        )
    }

    @Test
    fun `selectCandidatePlans emits adaptive, muxed, and HLS fallback plans in priority order`() {
        val sampleJson = JSONObject().apply {
            put(
                "videoDetails",
                JSONObject()
                    .put("title", "Fallback Test Video")
                    .put("author", "Creator")
                    .put("lengthSeconds", "120")
            )
            put(
                "streamingData",
                JSONObject()
                    .put(
                        "formats",
                        JSONArray().put(
                            JSONObject()
                                .put("itag", 18)
                                .put("url", "https://cdn.example.com/mux_360.mp4")
                                .put("mimeType", "video/mp4; codecs=\"avc1.42001E, mp4a.40.2\"")
                                .put("width", 640)
                                .put("height", 360)
                                .put("bitrate", 650000)
                                .put("contentLength", "8000000")
                        )
                    )
                    .put(
                        "adaptiveFormats",
                        JSONArray()
                            .put(
                                JSONObject()
                                    .put("itag", 136)
                                    .put("url", "https://cdn.example.com/video_720.mp4")
                                    .put("mimeType", "video/mp4; codecs=\"avc1.4d401f\"")
                                    .put("width", 1280)
                                    .put("height", 720)
                                    .put("bitrate", 1400000)
                                    .put("contentLength", "20000000")
                            )
                            .put(
                                JSONObject()
                                    .put("itag", 140)
                                    .put("url", "https://cdn.example.com/audio_128.m4a")
                                    .put("mimeType", "audio/mp4; codecs=\"mp4a.40.2\"")
                                    .put("bitrate", 130000)
                                    .put("contentLength", "2000000")
                            )
                    )
                    .put("hlsManifestUrl", "https://manifest.example.com/master.m3u8")
            )
        }

        val parsed = YoutubeStreamExtractor.parsePlayerResponseJson("dQw4w9WgXcQ", sampleJson)
        val plans = YoutubeStreamExtractor.selectCandidatePlans(parsed, 720, "720p")
        assertEquals(3, plans.size)
        assertTrue(plans[0] is DownloadPlan.AdaptiveSplit)
        assertTrue(plans[1] is DownloadPlan.MuxedStream)
        assertTrue(plans[2] is DownloadPlan.HlsStream)
    }

    @Test
    fun `parseCapturedWebViewUrl strips transient range and ump params while preserving signed tokens`() {
        val rawUrl = "https://rr3---sn-test.googlevideo.com/videoplayback" +
            "?expire=1799999999&ei=abc&ip=1.2.3.4&id=o-test&itag=136&source=youtube" +
            "&sparams=expire%2Cei%2Cip%2Cid%2Citag%2Csource%2Cmime%2Cclen" +
            "&mime=video%2Fmp4&clen=28000000&n=decodedN&pot=webPotToken" +
            "&range=0-131071&rn=1&rbuf=0&ump=1&srfvp=1&alr=yes"

        val parsed = YoutubeStreamExtractor.parseCapturedWebViewUrl(
            videoId = "dQw4w9WgXcQ",
            rawUrl = rawUrl,
            userAgent = "Mozilla/5.0 Test"
        )
        assertNotNull(parsed)
        assertEquals(136, parsed!!.itag)
        assertEquals(720, parsed.height)
        assertEquals(28_000_000L, parsed.contentLength)
        assertTrue(parsed.isVideo)
        assertTrue(!parsed.cleanUrl.contains("range="))
        assertTrue(!parsed.cleanUrl.contains("ump="))
        assertTrue(!parsed.cleanUrl.contains("srfvp="))
        assertTrue(parsed.cleanUrl.contains("pot=webPotToken"))
        assertTrue(parsed.cleanUrl.contains("n=decodedN"))
        assertTrue(parsed.cleanUrl.contains("clen=28000000"))

        val sqLiveUrl = "$rawUrl&sq=12"
        assertEquals(
            null,
            YoutubeStreamExtractor.parseCapturedWebViewUrl("dQw4w9WgXcQ", sqLiveUrl, "Mozilla/5.0 Test")
        )

        val sabrAitagsUrl = "$rawUrl&aitags=134%2C136%2C140"
        assertEquals(
            null,
            YoutubeStreamExtractor.parseCapturedWebViewUrl("dQw4w9WgXcQ", sabrAitagsUrl, "Mozilla/5.0 Test")
        )

        val sabrFlagUrl = "$rawUrl&sabr=1"
        assertEquals(
            null,
            YoutubeStreamExtractor.parseCapturedWebViewUrl("dQw4w9WgXcQ", sabrFlagUrl, "Mozilla/5.0 Test")
        )

        val muxedNoClenUrl = "https://rr3---sn-test.googlevideo.com/videoplayback" +
            "?expire=1799999999&ei=abc&ip=1.2.3.4&id=o-test&itag=18&source=youtube" +
            "&mime=video%2Fmp4&pot=webPotToken"
        val parsedMuxed = YoutubeStreamExtractor.parseCapturedWebViewUrl(
            videoId = "dQw4w9WgXcQ",
            rawUrl = muxedNoClenUrl,
            userAgent = "Mozilla/5.0 Test"
        )
        assertNotNull(parsedMuxed)
        assertTrue(parsedMuxed!!.isMuxed)
        assertEquals(18, parsedMuxed.itag)
    }
}
