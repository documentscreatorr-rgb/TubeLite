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
}
