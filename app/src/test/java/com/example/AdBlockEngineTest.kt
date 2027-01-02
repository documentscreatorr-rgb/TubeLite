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
    fun `document start script differentiates watch container and enforces feed autoplay off`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true,
            initialPlaybackInFeeds = false
        )
        val browseStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = false,
            initialPlaybackInFeeds = false
        )

        assertTrue(watchStart.contains("window.__tlIsWatchContainer = true"))
        assertTrue(browseStart.contains("window.__tlIsWatchContainer = false"))
        assertTrue(browseStart.contains("HTMLMediaElement.prototype.play"))
        assertTrue(browseStart.contains("readFeedAutoplayFlag"))
        assertTrue(browseStart.contains("return false;"))
        assertTrue(watchStart.contains("Array.prototype.slice.call(arguments)"))
        assertTrue(watchStart.contains("document.addEventListener('visibilitychange'"))
    }

    @Test
    fun `injection script includes trusted tap guard single morph watch CSS feed disable and bridge hooks`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(playbackInFeedsEnabled = false),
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
        assertTrue(watchScript.contains("#inline-preview-player"))
        assertTrue(watchScript.contains("__tl_feed_autoplay"))
        assertFalse(watchScript.contains("if (v.closest('#movie_player, .html5-video-player, #player-container-id, #player')) {\n              return false;"))
    }

    @Test
    fun `zoom and seek scripts target fullscreenElement inline transform and absolute seek`() {
        val engine = AdBlockEngine(isEnabled = true)
        val zoomIn = engine.buildSetVideoZoomScript(scale = 1.45f, panNormX = 0.1f, panNormY = -0.05f, animated = true)
        val zoomReset = engine.buildSetVideoZoomScript(scale = 1.0f, panNormX = 0f, panNormY = 0f, animated = false)
        val fillQuery = engine.buildQueryZoomFillScaleScript()
        val timeQuery = engine.buildGetVideoTimeStateScript()
        val absSeek = engine.buildSeekAbsoluteScript(125)

        assertTrue(zoomIn.contains("document.fullscreenElement"))
        assertTrue(zoomIn.contains("setProperty('transform', transformVal, 'important')"))
        assertTrue(zoomReset.contains("removeProperty('transform')"))
        assertTrue(fillQuery.contains("document.fullscreenElement"))
        assertTrue(timeQuery.contains("cur + '|' + dur"))
        assertTrue(absSeek.contains("let target = Math.max(0, 125)"))
        assertTrue(absSeek.contains("reportPlaybackProgress"))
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

    @Test
    fun `injection script detects open video settings menus and reports via WebBridge`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(watchScript.contains("detectVideoSettingsMenuOpen"))
        assertTrue(watchScript.contains("reportVideoMenuState"))
        assertTrue(watchScript.contains("ytm-bottom-sheet-renderer"))
        assertTrue(watchScript.contains(".bottom-sheet-layout-content-wrapper"))
        assertTrue(watchScript.contains("c3-overlay"))
        assertTrue(watchScript.contains("touch-action: pan-y !important"))
        assertTrue(watchScript.contains("'opened', 'open', 'hidden', 'aria-hidden', 'aria-expanded', 'visibility'"))
        assertTrue(watchScript.contains(".ytp-settings-menu"))
        assertTrue(watchScript.contains("setVideoMenuOpen"))
        assertTrue(watchScript.contains("data-tubelite-native-scrub=\"true\""))
    }

    @Test
    fun `paused watch video only resumes via explicit Play or Pause controls`() {
        val engine = AdBlockEngine(isEnabled = true)
        val docStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true,
            initialPlaybackInFeeds = false
        )
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(docStart.contains("__tlUserPausedWatchKey"))
        assertTrue(docStart.contains("__tlExplicitPlayTapAt"))
        assertTrue(watchScript.contains("isExplicitPlayPauseButton"))
        assertTrue(watchScript.contains("Clicking anywhere else on a paused video must NOT resume playback"))
        assertFalse(watchScript.contains("if (!clickedChromeControl && video && video.paused"))
    }

    @Test
    fun `native scrub scripts read live time set safety expire and commit clean seek without locking portrait controls`() {
        val engine = AdBlockEngine(isEnabled = true)
        val begin = engine.buildBeginNativeScrubScript()
        val preview = engine.buildPreviewNativeScrubScript(95)
        val end = engine.buildEndNativeScrubScript(95)

        assertTrue(begin.contains("p.getCurrentTime"))
        assertTrue(begin.contains("data-tubelite-native-scrub"))
        assertTrue(begin.contains("__tlScrubExpireTimer"))
        assertTrue(preview.contains("data-tubelite-native-scrub"))
        assertTrue(end.contains("removeAttribute('data-tubelite-native-scrub')"))
        assertTrue(end.contains("const explicitTarget = 95"))
        assertTrue(end.contains("p.seekTo(target, true)"))
        assertFalse(end.contains("hideControls"))
    }

    @Test
    fun `portrait controls remain tappable and document-start CSS eliminates white topbar flash`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchDocStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true,
            initialPlaybackInFeeds = false,
            isDarkTheme = false
        )
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = false,
            settings = AppSettings(),
            isWatchWebView = true
        )

        // Portrait ytm-custom-control must never have pointer blocking or forced autohide
        assertFalse(watchScript.contains("ensureControlsAutoFadeWhenPlaying"))
        assertFalse(watchScript.contains("ytm-custom-control.fadeout"))
        assertFalse(watchScript.contains("p.hideControls()"))

        // Document-start CSS must hide white #header-bar/skeletons with valid CSS hex (no raw JS $ template bug)
        assertTrue(watchDocStart.contains("ytm-mobile-topbar-renderer"))
        assertTrue(watchDocStart.contains("header#header-bar"))
        assertTrue(watchDocStart.contains("tp-yt-app-header"))
        assertTrue(watchDocStart.contains("yt-page-navigation-progress"))
        assertTrue(watchDocStart.contains("background-color: #000000 !important;"))
        assertTrue(watchDocStart.contains("document.documentElement.style.setProperty('background-color'"))
        assertFalse(watchDocStart.contains("\$baseDocBg"))
        assertFalse(watchDocStart.contains("\$watchSkeletonBg"))

        // Simulated fullscreen hooks keep watch video inside Chromium compositor and trigger layout resize
        assertTrue(watchDocStart.contains("__tlEnterSimulatedFullscreen"))
        assertTrue(watchDocStart.contains("__tlExitSimulatedFullscreen"))
        assertTrue(watchDocStart.contains("setSimulatedFullscreen"))
        assertTrue(watchDocStart.contains("webkitEnterFullscreen"))
        assertTrue(watchDocStart.contains("new Event('resize')"))
        assertTrue(watchDocStart.contains("--yt-spec-brand-background-primary"))

        // Landscape zoom keeps player at z-index 1 under #player-control-overlay/controls (z-index 9999)
        assertTrue(watchScript.contains("overflow: hidden !important;"))
        assertTrue(watchScript.contains("z-index: 9990 !important;"))
        assertTrue(watchScript.contains("z-index: 1 !important;"))
        assertTrue(watchScript.contains("z-index: 9999 !important;"))
        assertTrue(watchScript.contains("z-index: auto !important;"))
        assertTrue(watchScript.contains("#player-control-overlay"))
        assertTrue(watchScript.contains("position: fixed !important;"))
        assertTrue(watchScript.contains("pointer-events: none !important;"))
        assertTrue(watchScript.contains("--yt-spec-brand-background-primary"))
        assertTrue(watchScript.contains("svg:not([data-tl-blue-done])"))

        // Subheader/chip-bar shadows and SSR topbar skeletons are suppressed cleanly without hiding search results or shelf headers
        assertTrue(watchDocStart.contains("[class*=\"chip-bar\" i]"))
        assertTrue(watchDocStart.contains("ytm-search-sub-menu-renderer"))
        assertTrue(watchDocStart.contains(".skeleton-header"))
        assertTrue(watchDocStart.contains(".skeleton-topbar"))
        assertTrue(watchDocStart.contains("__tlAttachShadowPatched"))
        assertTrue(watchDocStart.contains("box-shadow: none !important;"))
        assertFalse(watchDocStart.contains("\n                .header,\n"))
        assertFalse(watchDocStart.contains("ytm-search-header-renderer"))
        assertFalse(watchScript.contains("\n            .header,\n"))

        // SSR topbar suppression observes document with subtree: true and wakes landscape controls smoothly
        assertTrue(watchDocStart.contains("docStartObs.observe(document, { childList: true, subtree: true });"))
        val landscapeOn = engine.buildSetLandscapeWatchScript(true)
        assertTrue(landscapeOn.contains("wakeLandscapeControlsOnce"))
        assertTrue(landscapeOn.contains("wakeUpControls"))
    }

    @Test
    fun `zoom targets html5-video-container with active video ranking and SPA navigator routes internal links`() {
        val engine = AdBlockEngine(isEnabled = true)
        val zoomIn = engine.buildSetVideoZoomScript(scale = 1.65f, panNormX = 0.08f, panNormY = -0.04f, animated = true)
        val fillQuery = engine.buildQueryZoomFillScaleScript()
        val spaNav = engine.buildNavigateSpaScript("https://m.youtube.com/results?search_query=1921%20movie")

        assertTrue(zoomIn.contains(".html5-video-container"))
        assertTrue(zoomIn.contains("readyState > 0 && a.videoWidth > 0"))
        assertTrue(fillQuery.contains("readyState > 0 && a.videoWidth > 0"))
        assertTrue(spaNav.contains("__tubeliteNavigateSpa"))
        assertTrue(spaNav.contains("https://m.youtube.com/results?search_query=1921%20movie"))
    }

    @Test
    fun `search results fast-allow and portrait watch keeps blueish shell below black player`() {
        val engine = AdBlockEngine(isEnabled = true)

        assertFalse(engine.shouldBlockRequest("https://m.youtube.com/results?search_query=1921+movie"))
        assertFalse(engine.shouldBlockRequest("https://m.youtube.com/shorts/abc123"))
        assertFalse(engine.shouldBlockRequest("https://m.youtube.com/@ShemarooFilmiGaane"))

        val watchDocStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true,
            initialPlaybackInFeeds = false,
            isDarkTheme = false
        )
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = false,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(watchDocStart.contains("document.documentElement.style.setProperty('background-color', '#E4EEFF', 'important')"))
        assertTrue(watchDocStart.contains("#player-container-id, .player-container, #player, #movie_player, .html5-video-player, ytm-player"))
        assertTrue(watchDocStart.contains("::-webkit-scrollbar {"))
        assertFalse(watchDocStart.contains(".search-results-skeleton,\n"))
        assertTrue(watchScript.contains("background-color: #E4EEFF !important;"))
        assertTrue(watchScript.contains("background-color: #000000 !important;"))
        assertTrue(watchScript.contains("return afterKey !== beforeKey;"))
        assertTrue(watchScript.contains("(video.currentTime || 0) >= 0.25 && userPausedWatchKey === location.href"))
    }

    @Test
    fun `autoplay kickstart and feed enforcement never toggle autonav or corrupt MSE sources and menu climb stops at player chrome`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(playbackInFeedsEnabled = false),
            isWatchWebView = true
        )

        // Play kickstart must never wildcard-match "Autoplay is on/off" inside player chrome
        assertFalse(watchScript.contains("ytm-custom-control button[aria-label*=\"Play\" i]"))
        assertTrue(watchScript.contains("!playLabel.includes('autoplay')"))
        assertTrue(watchScript.contains("ytm-custom-control button[aria-label=\"Play\" i]"))

        // Autoplay/autonav switches must not trigger player-menu timers or solid pill overlays
        assertTrue(watchScript.contains("clickedSwitchControl"))
        assertFalse(watchScript.contains("button[aria-label*=\"Autoplay\" i][aria-checked=\"true\"]"))
        assertTrue(watchScript.contains(".ytp-autonav-toggle-button[aria-checked=\"true\"]::after"))

        // Feed playback toggle must pause cleanly without stripping MSE blob src via removeAttribute('src')
        assertFalse(watchScript.contains("removeAttribute('src')"))

        // Landscape menu-surface climb must stop at player chrome wrappers and avoid broad list-item selectors
        assertTrue(watchScript.contains("id === 'player-control-overlay'"))
        assertTrue(watchScript.contains("tag === 'yt-player-controls-overlay'"))
        assertTrue(watchScript.contains("tag === 'ytm-watch'"))
        assertFalse(watchScript.contains("'yt-list-item-view-model',"))
        assertTrue(watchScript.contains("st.pointerEvents === 'none'"))
    }

    @Test
    fun `double-tap seeking never locks userPausedWatchKey, resumes after seeked or canplay, and avoids full wildcard shadow scans`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        // Double-tap & seeking listeners prevent false pause locks and resume after buffering
        assertTrue(watchScript.contains("document.addEventListener('dblclick'"))
        assertTrue(watchScript.contains("document.addEventListener('seeking'"))
        assertTrue(watchScript.contains("document.addEventListener('seeked'"))
        assertTrue(watchScript.contains("seekResumePendingUntil"))
        assertTrue(watchScript.contains("isSeekPause"))
        assertTrue(watchScript.contains("if (!miniOrPip && !inSeekResume && video && (video.currentTime || 0) >= 3.0) return;"))

        // Performance guards: no wildcard '*' scan inside queryAllDeep, throttled recolor & timeupdate
        assertFalse(watchScript.contains("fullScan ? '*' : SHADOW_HOST_HINT"))
        assertTrue(watchScript.contains("lastRecolorAt"))
        assertTrue(watchScript.contains("lastTimeUpdateCheckAt"))
    }

    @Test
    fun `seek pipeline prevents AbortError muting, double-seek overwrites, and slider cancellation`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )
        val mainSeek = engine.buildMainSeekByScript(10)
        val absSeek = engine.buildSeekAbsoluteScript(125)
        val endScrub = engine.buildEndNativeScrubScript(125)

        // Never mute/re-play on AbortError during MSE seek; only fallback on NotAllowedError
        assertTrue(watchScript.contains("err && err.name === 'NotAllowedError'"))
        // Never call playVideo/play while browser is mid-seek; coalesce seeked resumes cleanly
        assertTrue(watchScript.contains("if (!video || video.ended || video.seeking) return;"))
        assertTrue(watchScript.contains("scheduleCleanSeekResume(160)"))
        // Slider touch-action none CSS & native bridge lock prevent Chromium touchcancel / gesture hijack
        assertTrue(watchScript.contains("touch-action: none !important;"))
        assertTrue(watchScript.contains("setScrubberTouchActive"))

        // When p.seekTo exists, do not run conflicting 160-170ms v.currentTime overwrite timers
        assertFalse(mainSeek.contains("Math.abs(nowCur - target) > 3.5"))
        assertFalse(absSeek.contains("Math.abs(nowCur - target) > 3.5"))
        assertFalse(endScrub.contains("Math.abs(nowCur - target) > 3.5"))
        // Clamp seeks away from EOF so slider/swipe doesn't accidentally finish playback
        assertTrue(absSeek.contains("Math.min(dur - 1.5, target)"))
        assertTrue(endScrub.contains("Math.min(dur - 1.5, target)"))
    }

    @Test
    fun `quality and settings menu scroll rules and touch protection remain configured`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        // Full bottom-sheet / quality navigation scroll rules in both portrait & landscape
        assertTrue(watchScript.contains("max-height: calc(100dvh - 32px) !important;"))
        assertTrue(watchScript.contains("padding-bottom: 36px !important;"))
        assertTrue(watchScript.contains(".ytp-panel-menu"))
        assertTrue(watchScript.contains("ytm-option-list-renderer"))
        assertTrue(watchScript.contains("menuSurfaceInteractionAt"))
        assertTrue(watchScript.contains("if (inMenuSurface) {"))
        assertTrue(watchScript.contains("updateScrubberTouchLock(true);"))
    }

    @Test
    fun `landscape lock syncs with player controls, wakes controls on unlock, and keeps below-player tree intact`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )
        val landscapeOn = engine.buildSetLandscapeWatchScript(true)
        val lockOn = engine.buildSetScreenLockedScript(true)
        val lockOff = engine.buildSetScreenLockedScript(false)

        // Smooth Portrait <-> Landscape hides below-player content visually without display:none teardown
        assertTrue(watchScript.contains("__tlTransitionPauseUntil"))
        assertTrue(landscapeOn.contains("__tlTransitionPauseUntil"))

        // Controls visibility observer & detector report state via WebBridge
        assertTrue(watchScript.contains("detectPlayerControlsVisible"))
        assertTrue(watchScript.contains("attachControlsObserver"))
        assertTrue(watchScript.contains("setPlayerControlsVisible"))
        assertTrue(watchScript.contains("html[data-tubelite-locked=\"true\"]"))

        // Screen lock/unlock scripts manage data-tubelite-locked and wake controls on unlock
        assertTrue(lockOn.contains("setAttribute('data-tubelite-locked', 'true')"))
        assertTrue(lockOff.contains("removeAttribute('data-tubelite-locked')"))
        assertTrue(lockOff.contains("wakeUpControls"))
        assertTrue(lockOff.contains("__tlReportControlsVisibility"))
    }

    @Test
    fun `shorts tap surface resumes paused Shorts and battery CSS disables ambient cinematics and heavy blurs`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        // Shorts pause -> play recovery
        assertTrue(watchScript.contains("function isShortsRoute()"))
        assertTrue(watchScript.contains("function isShortsVideoTapSurface(target, path)"))
        assertTrue(watchScript.contains("ytm-reel-video-renderer"))
        assertTrue(watchScript.contains("const isShortsSurface = isShortsVideoTapSurface(target, path);"))
        assertTrue(watchScript.contains("if (location.href !== expectedHref || !isShortsRoute()) return;"))

        // Android 7+ smoothness & battery savings: no ambient #cinematics / backdrop-filter blur / heavy root attr scans
        assertTrue(watchScript.contains("#cinematics,"))
        assertTrue(watchScript.contains("backdrop-filter: none !important;"))
        assertFalse(watchScript.contains("attributeFilter: ['childList'") )
        assertTrue(watchScript.contains("attributeFilter: ['opened', 'open', 'hidden', 'aria-hidden', 'aria-expanded', 'visibility']"))
    }

    @Test
    fun `browse and search scripts inject Not Interested into 3-dot card menus and filter dismissed or similar videos`() {
        val engine = AdBlockEngine(isEnabled = true)
        val browseScript = engine.buildInjectionScript(
            isDarkTheme = false,
            settings = AppSettings(),
            isWatchWebView = false
        )

        assertTrue(browseScript.contains("tubelite-menu-not-interested-item"))
        assertTrue(browseScript.contains("hasNativeNotInterestedRow"))
        assertTrue(browseScript.contains("isVideoSettingsSheet"))
        assertTrue(browseScript.contains("captureOverflowCardContextIfApplicable"))
        assertTrue(browseScript.contains("applyNotInterestedFeedFilter"))
        assertTrue(browseScript.contains("window.TubeLiteBridge.requestNotInterested"))
        assertTrue(browseScript.contains("[data-tl-not-interested=\"true\"]"))

        val profile = com.example.data.repository.NotInterestedProfile(
            videoIds = listOf("dQw4w9WgXcQ"),
            channelWeights = mapOf("/@example" to 2),
            topicWeights = mapOf("prank" to 2, "clickbait" to 1)
        )
        val syncScript = engine.buildSyncNotInterestedProfileScript(profile)
        val restoreScript = engine.buildRestoreNotInterestedCardScript("dQw4w9WgXcQ", com.example.data.repository.NotInterestedProfile())

        assertTrue(syncScript.contains("dQw4w9WgXcQ"))
        assertTrue(syncScript.contains("__tubeliteApplyNotInterestedFilter"))
        assertTrue(restoreScript.contains("removeAttribute('data-tl-not-interested')"))
    }

    @Test
    fun `shorts tap intent captures paused state on pointerdown and ignores overlay textContent`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(watchScript.contains("pendingPlayerTapIntent"))
        assertTrue(watchScript.contains("capturePlayerTapIntent"))
        val shortsFnStart = watchScript.indexOf("function isShortsVideoTapSurface(target, path)")
        val shortsFnEnd = watchScript.indexOf("function findInPathOrClosest", shortsFnStart)
        val shortsFn = watchScript.substring(shortsFnStart, shortsFnEnd)
        assertFalse(shortsFn.contains("btn.textContent || ''"))
        assertTrue(watchScript.contains("reel-player-overlay-view-model"))
        assertTrue(watchScript.contains("__tlOrigMediaPlay.call(cur.video)"))
        assertTrue(watchScript.contains("id === 'shorts-player' || id === 'shorts-container'"))
        assertTrue(watchScript.contains("if (Number.isFinite(clientY) && isDedicatedWatchPage() && !isShortsRoute())"))
        assertTrue(watchScript.contains("(nowPause - (window.__tlExplicitPlayTapAt || 0)) >= 1500"))
        assertTrue(watchScript.contains("pTag === 'ytm-shorts-page'"))
    }

    @Test
    fun `scrubber touch lock throttles heavy work and resumes cleanly on release`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(watchScript.contains("scrubberTouchActive || root.hasAttribute('data-tubelite-native-scrub')"))
        assertTrue(watchScript.contains("scheduleCleanSeekResume(110)"))
        assertTrue(watchScript.contains("yt-player-controls-overlay"))
    }

    @Test
    fun `card 3-dot overflow intercepts into native requestOpenCardMenu drawer with offline download`() {
        val engine = AdBlockEngine(isEnabled = true)
        val browseScript = engine.buildInjectionScript(
            isDarkTheme = false,
            settings = AppSettings(),
            isWatchWebView = false
        )

        assertTrue(browseScript.contains("window.TubeLiteBridge.requestOpenCardMenu"))
        assertTrue(browseScript.contains("closeOpenBottomSheet()"))
        assertTrue(browseScript.contains("isCardMenu && bridgeHasCardMenu"))
    }

    @Test
    fun `pale dark-blue palette, transparent play-pause button, and chaptered blue progress bar remain active`() {
        val engine = AdBlockEngine(isEnabled = true)
        val darkDocStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true,
            initialPlaybackInFeeds = false,
            isDarkTheme = true
        )
        val darkWatchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(darkDocStart.contains("#0E1520"))
        assertTrue(darkDocStart.contains("#141E2C"))
        assertTrue(darkWatchScript.contains("#0E1520"))
        assertTrue(darkDocStart.contains("YTM-CUSTOM-CONTROL"))
        assertTrue(darkWatchScript.contains(".player-control-play-pause-icon svg circle[fill*=\"rgba\"]"))
        assertTrue(darkWatchScript.contains(".ytChapteredProgressBarChapteredPlayerBarFill"))
        assertTrue(darkWatchScript.contains("#ff2791"))
        assertTrue(darkWatchScript.contains("--yt-spec-themed-red: #0D6EFD !important;"))
    }

    @Test
    fun `smooth online bar scrubber, download playback protection, subscribe sync, and persistent Not Interested are wired`() {
        val engine = AdBlockEngine(isEnabled = true)
        val docStart = engine.buildDocumentStartAdBlockScript(
            initialAdBlockEnabled = true,
            isWatchContainer = true,
            initialPlaybackInFeeds = false,
            isDarkTheme = true
        )
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )
        val protectScript = engine.buildProtectWatchPlaybackScript(9000L)

        assertTrue(watchScript.contains("findFullProgressBarHost"))
        assertTrue(watchScript.contains("renderOnlineScrubHud"))
        assertTrue(watchScript.contains("commitBarScrub"))
        assertTrue(watchScript.contains("const minInterval = fastMode ? 750 : 1500;"))

        assertTrue(docStart.contains("__tlProtectPlaybackUntil"))
        assertTrue(watchScript.contains("__tubeliteProtectPlayback"))
        assertTrue(watchScript.contains("actionProtected"))
        assertTrue(protectScript.contains("window.__tubeliteProtectPlayback(9000)"))

        assertTrue(watchScript.contains("subscribe-button-view-model button"))
        assertFalse(watchScript.contains("return { name: name || 'YouTube Channel'"))
        assertTrue(watchScript.contains("const currentSig = ver + ':' + (meta.videoId || '') + ':'"))
        assertTrue(watchScript.contains("__tl_ni_profile"))
        assertTrue(watchScript.contains("hideCardAndGridWrapper"))
    }

    @Test
    fun `online scrubber uses direct 1to1 finger-X mapping without damping or TrustedHTML error and holds position on release`() {
        val engine = AdBlockEngine(isEnabled = true)
        val watchScript = engine.buildInjectionScript(
            isDarkTheme = true,
            settings = AppSettings(),
            isWatchWebView = true
        )

        assertTrue(watchScript.contains("(touch.clientX - rect.left) / rect.width"))
        assertFalse(watchScript.contains("damping = dy > 34"))
        assertFalse(watchScript.contains("scrubHudEl.innerHTML"))
        assertTrue(watchScript.contains("ensureOnlineScrubHudParts"))
        assertTrue(watchScript.contains("queryAllDeep(document, barCandidateSel, false)"))
        assertTrue(watchScript.contains("document.addEventListener('pointermove'"))
        assertTrue(watchScript.contains("scrubCommitHold"))
        assertTrue(watchScript.contains("ignoreStaleProgressUntil"))
        assertTrue(watchScript.contains("syncNativeBarVisualRatio"))
    }
}
