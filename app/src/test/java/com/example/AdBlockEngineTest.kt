package com.example

import com.example.adblock.AdBlockEngine
import com.example.data.repository.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdBlockEngineTest {

    @Test
    fun `shouldBlockRequest allows core playback and blocks ad endpoints`() {
        val engine = AdBlockEngine(isEnabled = true)

        assertFalse(engine.shouldBlockRequest("https://rr3---sn-a5mekn7k.googlevideo.com/videoplayback?id=abc"))
        assertFalse(engine.shouldBlockRequest("https://m.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertFalse(engine.shouldBlockRequest("https://m.youtube.com/youtubei/v1/player?key=test"))
        assertFalse(engine.shouldBlockRequest("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"))

        assertTrue(engine.shouldBlockRequest("https://googleads.g.doubleclick.net/pagead/id"))
        assertTrue(engine.shouldBlockRequest("https://m.youtube.com/youtubei/v1/player/ad_break"))
        assertTrue(engine.shouldBlockRequest("https://m.youtube.com/api/stats/ads?v=123"))
        assertEquals(3, engine.getBlockedCount())
    }

    @Test
    fun `document start script differentiates watch container and patches XHR safely`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true
        )
        val browseStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = false
        )

        assertTrue(watchStart.contains("window.__tlIsWatchContainer = true"))
        assertTrue(browseStart.contains("window.__tlIsWatchContainer = false"))
        assertTrue(watchStart.contains("Array.prototype.slice.call(arguments)"))
        assertTrue(watchStart.contains("document.addEventListener('visibilitychange'"))
    }

    @Test
    fun `injection script includes trusted tap guard single morph watch CSS and bridge hooks`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(watchScript.contains("window.__tlIsWatchContainer = true"))
        assertTrue(watchScript.contains("data-tubelite-mini-watch=\"true\""))
        assertTrue(watchScript.contains("min(100vw, 177.78vh)"))
        assertTrue(watchScript.contains("min(100vh, 56.25vw)"))
        assertTrue(watchScript.contains(".player-control-play-pause-icon svg"))
        assertTrue(watchScript.contains("e.isTrusted === true"))
        assertTrue(watchScript.contains("requestOpenVideo"))
        assertTrue(watchScript.contains("requestOpenBrowseUrl"))
        assertTrue(watchScript.contains("requestMinimize"))
    }

    @Test
    fun `watch mini mode and stop scripts manage playback attributes cleanly`() {
        val engine = AdBlockEngine(isEnabled = true)
        val miniOn = engine.buildSetWatchMiniModeScript(true)
        val miniOff = engine.buildSetWatchMiniModeScript(false)
        val stopWatch = engine.buildStopWatchPlaybackScript()
        val toggleMute = engine.buildWatchToggleMuteScript()

        assertTrue(miniOn.contains("window.__tlWatchMiniActive = true"))
        assertTrue(miniOn.contains("data-tubelite-mini-watch"))
        assertTrue(miniOff.contains("window.__tlWatchMiniActive = false"))
        assertTrue(miniOff.contains("removeAttribute('data-tubelite-mini-watch')"))
        assertTrue(stopWatch.contains("stopVideo"))
        assertTrue(toggleMute.contains("setMuteState"))
    }
}
