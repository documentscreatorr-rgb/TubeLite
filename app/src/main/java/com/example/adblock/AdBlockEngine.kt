package com.example.adblock

import android.net.Uri
import android.webkit.WebResourceResponse
import com.example.data.repository.AppSettings
import com.example.data.repository.NotInterestedProfile
import org.json.JSONArray
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight, throttled network-level blocker, CSS cosmetic filter, video ad skipper,
 * sign-in/app-banner dismisser, and YouTube playback preference injector.
 */
class AdBlockEngine(
    @Volatile var isEnabled: Boolean = true,
    private val onBlockedCountChanged: ((Int) -> Unit)? = null
) {
    private val blockedCounter = AtomicInteger(0)

    fun setInitialBlockedCount(count: Int) {
        blockedCounter.set(count.coerceAtLeast(0))
    }

    fun getBlockedCount(): Int = blockedCounter.get()

    fun resetBlockedCount() {
        blockedCounter.set(0)
        onBlockedCountChanged?.invoke(0)
    }

    fun shouldBlockRequest(url: String): Boolean {
        if (!isEnabled || url.length < 12) return false
        if (url.startsWith("data:", ignoreCase = true) ||
            url.startsWith("blob:", ignoreCase = true) ||
            url.startsWith("about:", ignoreCase = true)
        ) {
            return false
        }

        // Ultra-fast allow for media chunks & manifests without allocating lowercase copies.
        if (url.contains("googlevideo.com", ignoreCase = true)) {
            return false
        }
        if (url.startsWith("https://i.ytimg.com/", ignoreCase = true) ||
            url.startsWith("https://i9.ytimg.com/", ignoreCase = true) ||
            url.startsWith("https://s.ytimg.com/", ignoreCase = true) ||
            url.startsWith("https://yt3.ggpht.com/", ignoreCase = true) ||
            url.startsWith("https://yt3.googleusercontent.com/", ignoreCase = true) ||
            url.startsWith("https://lh3.googleusercontent.com/", ignoreCase = true) ||
            url.startsWith("https://fonts.gstatic.com/", ignoreCase = true) ||
            url.startsWith("https://fonts.googleapis.com/", ignoreCase = true) ||
            url.startsWith("https://www.gstatic.com/youtube/", ignoreCase = true) ||
            url.startsWith("https://youtubei.googleapis.com/", ignoreCase = true) ||
            url.startsWith("https://jnn-pa.googleapis.com/", ignoreCase = true) ||
            url.startsWith("https://www.google.com/js/th/", ignoreCase = true)
        ) {
            return false
        }

        val lower = url.lowercase()
        val schemeIdx = lower.indexOf("://")
        val hostStart = if (schemeIdx >= 0) schemeIdx + 3 else 0
        val pathStart = lower.indexOf('/', hostStart)
        val queryStart = lower.indexOf('?', hostStart)
        val hostEnd = when {
            pathStart >= 0 && queryStart >= 0 -> minOf(pathStart, queryStart)
            pathStart >= 0 -> pathStart
            queryStart >= 0 -> queryStart
            else -> lower.length
        }
        val rawHost = if (hostEnd > hostStart) lower.substring(hostStart, hostEnd) else ""
        val portIdx = rawHost.indexOf(':')
        val host = if (portIdx >= 0) rawHost.substring(0, portIdx) else rawHost
        if (host.isEmpty()) return false

        val path = if (pathStart >= 0) {
            if (queryStart > pathStart) lower.substring(pathStart, queryStart) else lower.substring(pathStart)
        } else ""

        if (host == "m.youtube.com" || host == "www.youtube.com") {
            if (path.startsWith("/s/") ||
                path == "/sw.js" ||
                path == "/watch" ||
                path == "/results" ||
                path == "/shorts" ||
                path.startsWith("/shorts/") ||
                path.startsWith("/channel/") ||
                path.startsWith("/@") ||
                path == "/get_video_info" ||
                path == "/api/timedtext" ||
                path == "/api/stats/playback" ||
                path == "/api/stats/watchtime" ||
                path == "/api/stats/atr" ||
                path.startsWith("/youtubei/v1/player") && !path.startsWith("/youtubei/v1/player/ad_break") ||
                path.startsWith("/youtubei/v1/next") ||
                path.startsWith("/youtubei/v1/browse") ||
                path.startsWith("/youtubei/v1/search")
            ) {
                return false
            }
        }

        // O(1) exact and parent-domain lookup without linear set scan.
        if (host in BLOCKED_HOSTS) {
            incrementBlockedCount()
            return true
        }
        var dot = host.indexOf('.')
        while (dot >= 0 && dot + 1 < host.length) {
            val parent = host.substring(dot + 1)
            if (parent in BLOCKED_HOSTS) {
                incrementBlockedCount()
                return true
            }
            dot = host.indexOf('.', dot + 1)
        }

        if (host.endsWith("youtube.com")) {
            for (i in BLOCKED_YOUTUBE_PATHS.indices) {
                if (path.startsWith(BLOCKED_YOUTUBE_PATHS[i])) {
                    incrementBlockedCount()
                    return true
                }
            }
        }

        for (i in BLOCKED_URL_SUBSTRINGS.indices) {
            if (lower.contains(BLOCKED_URL_SUBSTRINGS[i])) {
                incrementBlockedCount()
                return true
            }
        }

        return false
    }

    /**
     * Returns valid empty JSON `{}` or no-op JS for blocked YouTube ad/telemetry endpoints
     * so the player never stalls on MIME errors or retry timeouts, and 204 for pixel pings.
     */
    fun createResponseForBlockedUrl(url: String): WebResourceResponse {
        val lower = url.lowercase()
        val corsHeaders = mapOf(
            "Cache-Control" to "no-store",
            "Access-Control-Allow-Origin" to "*"
        )
        return when {
            lower.endsWith(".js") ||
                lower.contains("imasdk.googleapis.com") ||
                lower.contains("adsbygoogle") ||
                lower.contains("gpt.js") ||
                lower.contains("gtm.js") ||
                lower.contains("analytics.js") ||
                lower.contains("/pagead/js") -> {
                WebResourceResponse(
                    "application/javascript",
                    "UTF-8",
                    200,
                    "OK",
                    corsHeaders,
                    ByteArrayInputStream("/* ok */".toByteArray(Charsets.UTF_8))
                )
            }
            lower.contains("/youtubei/v1/player/ad_break") ||
                lower.contains("/youtubei/v1/log_event") ||
                lower.contains("/get_midroll_info") ||
                lower.contains("doubleclick.net") ||
                lower.contains("googlesyndication.com") ||
                lower.contains("googleadservices.com") ||
                lower.contains("/pagead/") ||
                lower.contains("/api/stats/ads") -> {
                WebResourceResponse(
                    "application/json",
                    "UTF-8",
                    200,
                    "OK",
                    corsHeaders,
                    ByteArrayInputStream("{}".toByteArray(Charsets.UTF_8))
                )
            }
            else -> createEmptyResponse()
        }
    }

    fun createEmptyResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            204,
            "No Content",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    fun recordSkippedAd() {
        if (!isEnabled) return
        incrementBlockedCount()
    }

    private fun incrementBlockedCount() {
        val count = blockedCounter.incrementAndGet()
        if (count <= 20 || count % 5 == 0) {
            onBlockedCountChanged?.invoke(count)
        }
    }

    /**
     * Lightweight runtime update script so toggling YouTube settings never re-injects
     * the full CSS/observer payload or triggers unnecessary DOM thrashing.
     */
    fun buildSyncSettingsScript(settings: AppSettings): String {
        val adBlock = settings.adBlockEnabled
        val hideShorts = settings.hideShortsEnabled
        val playbackInFeeds = settings.playbackInFeedsEnabled
        val cleanPlayer = settings.cleanPlayerEnabled
        val loop = settings.loopVideoEnabled
        val captions = settings.autoCaptionsEnabled
        val speed = settings.defaultPlaybackSpeed.coerceIn(0.25f, 2.0f)

        return """
        (function() {
          window.__tubeliteAdBlockEnabled = $adBlock;
          try {
            window.localStorage.setItem('__tl_adblock', '$adBlock');
            window.localStorage.setItem('__tl_feed_autoplay', '$playbackInFeeds');
          } catch (_) {}
          window.__tubeliteSettings = {
            hideShorts: $hideShorts,
            playbackInFeeds: $playbackInFeeds,
            cleanPlayer: $cleanPlayer,
            loopVideo: $loop,
            autoCaptions: $captions,
            defaultSpeed: $speed
          };
          const root = document.documentElement;
          root.setAttribute('data-tubelite-adblock', '$adBlock');
          root.setAttribute('data-tubelite-hide-shorts', '$hideShorts');
          root.setAttribute('data-tubelite-feed-autoplay', '$playbackInFeeds');
          root.setAttribute('data-tubelite-clean-player', '$cleanPlayer');
          if (typeof window.__tubeliteEnforceFeedPlayback === 'function') {
            window.__tubeliteEnforceFeedPlayback();
          }
          if (typeof window.__tubeliteApplyPlayerSettings === 'function') {
            window.__tubeliteApplyPlayerSettings(true);
          }
          if (typeof window.__tubeliteSyncAll === 'function') {
            window.__tubeliteSyncAll();
          }
        })();
        """.trimIndent()
    }

    /**
     * Runs before YouTube's inline/player scripts via DOCUMENT_START_SCRIPT (when supported)
     * to strip pre-roll/mid-roll ad payloads from ytInitialPlayerResponse, JSON.parse,
     * Response.prototype.json, and ad fetch requests before the player ever mounts an ad.
     */
    fun buildDocumentStartAdBlockScript(
        initialAdBlockEnabled: Boolean,
        isWatchContainer: Boolean = false,
        initialPlaybackInFeeds: Boolean = true,
        isDarkTheme: Boolean = false
    ): String {
        val defaultFlag = if (initialAdBlockEnabled) "true" else "false"
        val watchFlag = if (isWatchContainer) "true" else "false"
        val defaultFeedAutoplayFlag = if (initialPlaybackInFeeds) "true" else "false"
        val earlyBgHex = if (isDarkTheme) "#0E1520" else "#E4EEFF"
        val earlySurfaceHex = if (isDarkTheme) "#141E2C" else "#EDF4FF"
        val earlyElevatedHex = if (isDarkTheme) "#1A2638" else "#DCEBFF"
        val earlyTextHex = if (isDarkTheme) "#EBF2FA" else "#0B1930"
        val earlySubTextHex = if (isDarkTheme) "#9BB0CA" else "#445D85"
        val earlyChipBg = if (isDarkTheme) "rgba(110, 168, 229, 0.14)" else "rgba(13, 110, 253, 0.13)"
        val earlyDocBgHex = earlyBgHex
        val earlySkeletonBgHex = earlySurfaceHex
        return """
        (function() {
          if (window.__tubeliteDocStartInstalled) return;
          window.__tubeliteDocStartInstalled = true;
          try {
            if (document.documentElement && document.documentElement.style) {
              document.documentElement.style.setProperty('background-color', '$earlyDocBgHex', 'important');
              document.documentElement.style.setProperty('color', '$earlyTextHex', 'important');
            }
          } catch (_) {}

          function readAdBlockFlag() {
            if (typeof window.__tubeliteAdBlockEnabled === 'boolean') {
              return window.__tubeliteAdBlockEnabled;
            }
            try {
              const stored = window.localStorage.getItem('__tl_adblock');
              if (stored === 'true') return true;
              if (stored === 'false') return false;
            } catch (_) {}
            return $defaultFlag;
          }

          function readFeedAutoplayFlag() {
            if (window.__tubeliteSettings && typeof window.__tubeliteSettings.playbackInFeeds === 'boolean') {
              return window.__tubeliteSettings.playbackInFeeds;
            }
            try {
              const stored = window.localStorage.getItem('__tl_feed_autoplay');
              if (stored === 'true') return true;
              if (stored === 'false') return false;
            } catch (_) {}
            return $defaultFeedAutoplayFlag;
          }

          function isWatchOrShortsRoute() {
            const p = (location && location.pathname) ? location.pathname : '';
            const href = (location && location.href) ? location.href : '';
            return p.startsWith('/watch') || p.startsWith('/shorts') || p.startsWith('/live') || p.startsWith('/embed') || href.indexOf('watch?v=') !== -1;
          }

          function injectPreconnectHints() {
            if (!document.head || document.getElementById('tubelite-docstart-preconnect')) return;
            try {
              const marker = document.createElement('meta');
              marker.id = 'tubelite-docstart-preconnect';
              document.head.appendChild(marker);
              const origins = [
                'https://redirector.googlevideo.com',
                'https://i.ytimg.com',
                'https://youtubei.googleapis.com',
                'https://www.gstatic.com',
                'https://s.ytimg.com'
              ];
              for (let i = 0; i < origins.length; i++) {
                const link = document.createElement('link');
                link.rel = 'preconnect';
                link.href = origins[i];
                link.crossOrigin = 'anonymous';
                document.head.appendChild(link);
              }
              const dnsLink = document.createElement('link');
              dnsLink.rel = 'dns-prefetch';
              dnsLink.href = 'https://googlevideo.com';
              document.head.appendChild(dnsLink);
            } catch (_) {}
          }

          function injectEarlyBlueThemeCss() {
            try {
              if (document.documentElement && document.documentElement.style &&
                  document.documentElement.getAttribute('data-tubelite-landscape-watch') !== 'true') {
                document.documentElement.style.setProperty('background-color', '$earlyDocBgHex', 'important');
                document.documentElement.style.setProperty('color', '$earlyTextHex', 'important');
              }
              const STYLE_DOCSTART_ID = 'tubelite-docstart-blue-css';
              let st = document.getElementById(STYLE_DOCSTART_ID);
              if (!st) {
                st = document.createElement('style');
                st.id = STYLE_DOCSTART_ID;
              }
              const docStartCss = `
                :root, html, body, ytm-app {
                  --yt-spec-base-background: $earlyBgHex !important;
                  --yt-spec-brand-background-primary: $earlyBgHex !important;
                  --yt-spec-brand-background-secondary: $earlySurfaceHex !important;
                  --yt-spec-brand-background-solid: $earlyBgHex !important;
                  --yt-spec-raised-background: $earlySurfaceHex !important;
                  --yt-spec-menu-background: $earlyElevatedHex !important;
                  --yt-spec-inverted-background: $earlySurfaceHex !important;
                  --yt-spec-frosted-glass-background: $earlyBgHex !important;
                  --yt-spec-static-overlay-background-heavy: $earlySurfaceHex !important;
                  --yt-spec-general-background-a: $earlySurfaceHex !important;
                  --yt-spec-general-background-b: $earlyBgHex !important;
                  --yt-spec-general-background-c: $earlyElevatedHex !important;
                  --yt-spec-badge-chip-background: $earlyChipBg !important;
                  --yt-spec-additive-background: $earlyChipBg !important;
                  --yt-spec-text-primary: $earlyTextHex !important;
                  --yt-spec-text-secondary: $earlySubTextHex !important;
                  --yt-spec-static-brand-red: #0D6EFD !important;
                  --yt-spec-brand-icon-active: #0D6EFD !important;
                  --yt-spec-red-indicator: #0D6EFD !important;
                  --yt-spec-themed-blue: #0D6EFD !important;
                }
                *, *:focus, *:focus-visible {
                  outline: none !important;
                  -webkit-tap-highlight-color: transparent !important;
                }
                html:not([data-tubelite-mini-watch="true"]):not([data-tubelite-pip="true"]):not([data-tubelite-landscape-watch="true"]),
                html:not([data-tubelite-mini-watch="true"]):not([data-tubelite-pip="true"]):not([data-tubelite-landscape-watch="true"]) body,
                ytm-app, #app, .page-container {
                  background-color: $earlyDocBgHex !important;
                  color: $earlyTextHex !important;
                }
                ytm-browse, ytm-search,
                ytm-single-column-browse-results-renderer, ytm-single-column-watch-next-results-renderer,
                ytm-section-list-renderer, ytm-item-section-renderer, ytm-rich-grid-renderer,
                ytm-feed-filter-chip-bar-renderer, .chip-bar-container, .feed-filter-chip-bar-container,
                ytm-chip-bar-renderer, .rich-grid-chip-bar-wrapper, .chip-bar-wrapper, yt-chip-cloud-renderer,
                ytm-related-chip-cloud-renderer, ytm-search-sub-menu-renderer, yt-search-sub-menu-renderer,
                [class*="chip-bar" i], [class*="filter-chip" i],
                [class*="sub-menu" i], [class*="subheader" i], [class*="sub-header" i],
                ytm-watch-metadata, ytm-slim-video-metadata-section-renderer, #below, .watch-below-the-player {
                  background-color: $earlyBgHex !important;
                  background-image: none !important;
                  box-shadow: none !important;
                  border-bottom-color: transparent !important;
                  color: $earlyTextHex !important;
                }
                body > header,
                ytm-app > header,
                body > #header,
                ytm-app > #header,
                body > .header,
                ytm-app > .header,
                body > .header-container,
                ytm-app > .header-container,
                .topbar,
                #topbar,
                ytm-topbar,
                yt-topbar,
                ytm-header-bar,
                yt-header-bar,
                ytm-mobile-topbar-renderer,
                ytm-mobile-topbar-renderer *,
                yt-mobile-topbar-renderer,
                ytm-header-bar-renderer,
                ytm-header-bar-renderer *,
                tp-yt-app-header,
                #header-bar,
                #header-bar *,
                #masthead,
                #masthead-container,
                ytd-masthead,
                header#header-bar,
                header.mobile-topbar-header,
                header[role="banner"],
                .mobile-topbar-header,
                .mobile-topbar-header *,
                .mobile-topbar-header-background,
                .mobile-topbar-header-content,
                .ytm-topbar-header,
                ytm-topbar-header-background,
                .ytm-header-bar,
                .sticky-header,
                ytm-search-bar-renderer,
                ytm-searchbox,
                yt-searchbox,
                .ytSearchboxComponentHost,
                .ytSearchboxComponentInputBox,
                .search-bar-container,
                .searchbox-input-wrapper,
                ytm-mobile-topbar-renderer > header,
                .mobile-topbar-header-endpoint,
                ytm-pivot-bar-renderer,
                yt-page-navigation-progress,
                yt-page-navigation-progress #progress,
                ytm-navigation-progress-bar,
                ytm-navigation-progress-bar #progress,
                #progress.yt-page-navigation-progress,
                ytm-app > #progress,
                ytm-smart-app-banner-renderer,
                ytm-app-promo-banner-renderer,
                .smart-app-banner,
                .skeleton-header,
                .skeleton-topbar,
                .rich-grid-skeleton-header,
                .chip-bar-skeleton,
                .watch-skeleton-header {
                  display: none !important;
                  visibility: hidden !important;
                  position: fixed !important;
                  top: -9999px !important;
                  height: 0 !important;
                  min-height: 0 !important;
                  max-height: 0 !important;
                  margin: 0 !important;
                  padding: 0 !important;
                  overflow: hidden !important;
                  opacity: 0 !important;
                  box-shadow: none !important;
                  pointer-events: none !important;
                }
                ::-webkit-scrollbar {
                  display: none !important;
                  width: 0 !important;
                  height: 0 !important;
                }
                ytm-app, #app, .page-container, ytm-browse, ytm-search {
                  padding-top: 0 !important;
                  margin-top: 0 !important;
                }
                tp-yt-paper-spinner,
                tp-yt-paper-spinner-lite,
                .ytm-spinner,
                .spinner {
                  --paper-spinner-color: #0D6EFD !important;
                  --paper-spinner-layer-1-color: #0D6EFD !important;
                  --paper-spinner-layer-2-color: #389BFF !important;
                  border-color: rgba(13, 110, 253, 0.20) !important;
                  border-top-color: #0D6EFD !important;
                }
                ytm-ghost-card-renderer,
                .ghost-card,
                .rich-grid-skeleton,
                .watch-skeleton,
                .video-skeleton,
                .metadata-skeleton,
                .shelf-skeleton,
                .skeleton-bg-color,
                .animated-placeholder,
                [class*="skeleton" i] {
                  background-color: $earlySkeletonBgHex !important;
                  background-image: none !important;
                  box-shadow: none !important;
                }
                ytm-feed-nudge-renderer, feed-nudge-view-model, .feed-nudge, ytm-empty-state-renderer,
                ytm-search-nudge-renderer, ytm-comments-entry-point-header-renderer {
                  background-color: $earlySurfaceHex !important;
                  color: $earlyTextHex !important;
                }
                #player-container-id, .player-container, #player, #movie_player, .html5-video-player, ytm-player {
                  --yt-spec-base-background: #000000 !important;
                  --yt-spec-static-brand-red: #0D6EFD !important;
                  --yt-spec-themed-red: #0D6EFD !important;
                  --yt-spec-brand-icon-active: #0D6EFD !important;
                  --yt-spec-red-indicator: #0D6EFD !important;
                  background-color: #000000 !important;
                }
                svg [fill="#ff0000" i], svg [fill="#f00" i], svg [fill="#ff0033" i], svg [fill="#f03" i],
                svg [fill="#cc0000" i], svg [fill="#e62117" i], svg [fill="red" i],
                .ytp-play-progress, .ytp-swatch-background-color,
                .ytChapteredProgressBarChapteredPlayerBarFill, .ytProgressBarChaptersProgressBarPlayed,
                .ytProgressBarChapteredProgressBarPlayed,
                [class*="progress-bar-played" i], [class*="ProgressBarPlayed" i],
                [class*="ChapteredPlayerBarFill" i] {
                  fill: #0D6EFD !important;
                  background-color: #0D6EFD !important;
                  background-image: linear-gradient(90deg, #0D6EFD 0%, #389BFF 100%) !important;
                }
                #movie_player .html5-video-container, #movie_player video, ytm-player video, .html5-video-player video,
                ytm-custom-control, .player-controls-overlay {
                  filter: none !important;
                  background: transparent !important;
                }
                ytm-feed-nudge-renderer img, feed-nudge-view-model img, .feed-nudge img,
                ytm-empty-state-renderer img, ytm-search-nudge-renderer img, ytm-message-renderer img,
                ytm-feed-nudge-renderer canvas, feed-nudge-view-model canvas, [class*="nudge" i] canvas,
                img[src*="gstatic.com/youtube" i], img[src*="youtube.com/img" i], img[src*="youtube.com/yts" i],
                ytm-item-section-renderer img:not([src*="/vi/"]):not([src*="/vi_webp/"]):not([src*="ggpht.com"]):not([src*="googleusercontent.com"]) {
                  filter: hue-rotate(218deg) saturate(1.18) !important;
                }
              `;
              if (st.textContent !== docStartCss) {
                st.textContent = docStartCss;
              }
              const target = document.head || document.documentElement;
              if (target && st.parentNode !== target) {
                target.appendChild(st);
              } else if (document.head && target === document.head && document.head.lastElementChild !== st) {
                document.head.appendChild(st);
              }
            } catch (_) {}
          }
          injectEarlyBlueThemeCss();
          try {
            if (!window.__tlAttachShadowPatched && typeof Element !== 'undefined' && Element.prototype && typeof Element.prototype.attachShadow === 'function') {
              window.__tlAttachShadowPatched = true;
              const origAttachShadow = Element.prototype.attachShadow;
              Element.prototype.attachShadow = function(init) {
                const sr = origAttachShadow.apply(this, arguments);
                try {
                  const tag = (this.tagName || '').toUpperCase();
                  if (tag === 'YTM-MOBILE-TOPBAR-RENDERER' || tag === 'YT-MOBILE-TOPBAR-RENDERER' ||
                      tag === 'YTM-HEADER-BAR-RENDERER' || tag === 'YTM-SEARCH-BAR-RENDERER' ||
                      tag === 'YTM-TOPBAR' || tag === 'YT-TOPBAR') {
                    const s = document.createElement('style');
                    s.textContent = ':host, * { display: none !important; height: 0 !important; box-shadow: none !important; }';
                    sr.appendChild(s);
                  } else if (tag === 'YTM-FEED-FILTER-CHIP-BAR-RENDERER' || tag === 'YTM-CHIP-BAR-RENDERER' ||
                      tag === 'YTM-SEARCH-SUB-MENU-RENDERER' || tag === 'YT-SEARCH-SUB-MENU-RENDERER' ||
                      tag === 'YT-CHIP-CLOUD-RENDERER') {
                    const s = document.createElement('style');
                    s.textContent = ':host { background-color: $earlyBgHex !important; background-image: none !important; box-shadow: none !important; border: none !important; }';
                    sr.appendChild(s);
                  } else if (tag === 'YTM-CUSTOM-CONTROL' || tag === 'YT-PLAYER-CONTROLS-OVERLAY' ||
                      tag === 'YTM-PLAYER-CONTROLS-OVERLAY' || tag === 'YTM-PLAYER' ||
                      tag === 'YTM-PROGRESS-BAR' || tag === 'YT-PROGRESS-BAR' ||
                      tag === 'YTM-SHORTS-PLAYER' || tag === 'YT-SHORTS-PLAYER-CONTROLS' ||
                      tag === 'SHORTS-PLAYER-OVERLAY-VIEW-MODEL' || tag === 'REEL-PLAYER-OVERLAY-VIEW-MODEL') {
                    const s = document.createElement('style');
                    s.textContent = `
                      :host {
                        --yt-spec-static-brand-red: #0D6EFD !important;
                        --yt-spec-themed-red: #0D6EFD !important;
                        --yt-spec-brand-icon-active: #0D6EFD !important;
                        --yt-spec-red-indicator: #0D6EFD !important;
                      }
                      .player-control-play-pause-icon,
                      .player-controls-middle button,
                      .player-controls-middle [role="button"],
                      .icon-button.player-control-play-pause-icon,
                      .player-controls-middle .icon-button,
                      .reel-player-play-button,
                      .ytp-large-play-button,
                      .player-control-play-pause-icon > *,
                      .player-controls-middle button > *,
                      .player-control-play-pause-icon::before,
                      .player-control-play-pause-icon::after,
                      .player-controls-middle button::before,
                      .player-controls-middle button::after,
                      .player-controls-middle .yt-spec-touch-feedback-shape,
                      .player-controls-middle yt-touch-feedback-shape {
                        background: transparent !important;
                        background-color: transparent !important;
                        background-image: none !important;
                        border: none !important;
                        box-shadow: none !important;
                        backdrop-filter: none !important;
                        -webkit-backdrop-filter: none !important;
                      }
                      .player-control-play-pause-icon svg circle[fill*="rgba"],
                      .player-control-play-pause-icon svg circle[fill*="rgb(0"],
                      .player-control-play-pause-icon svg rect[fill*="rgba"],
                      .player-controls-middle svg circle[fill*="rgba"],
                      .player-controls-middle svg rect[fill*="rgba"],
                      .player-control-play-pause-icon svg [fill-opacity] {
                        display: none !important;
                        fill: transparent !important;
                      }
                      .ytp-play-progress, .ytp-swatch-background-color,
                      .ytChapteredProgressBarChapteredPlayerBarFill,
                      .ytProgressBarChaptersProgressBarPlayed,
                      .ytProgressBarChapteredProgressBarPlayed,
                      [class*="progress-bar-played" i], [class*="ProgressBarPlayed" i],
                      [class*="ChapteredPlayerBarFill" i],
                      [class*="Chapter" i] [class*="Played" i] {
                        background-image: linear-gradient(90deg, #0D6EFD 0%, #389BFF 100%) !important;
                        background-color: #0D6EFD !important;
                      }
                    `;
                    sr.appendChild(s);
                  }
                } catch (_) {}
                return sr;
              };
            }
          } catch (_) {}
          try {
            if (typeof MutationObserver === 'function') {
              const docStartObs = new MutationObserver(function() {
                const st = document.getElementById('tubelite-docstart-blue-css');
                if (!st || !st.parentNode || (document.head && document.head.lastElementChild !== st)) {
                  injectEarlyBlueThemeCss();
                }
              });
              try {
                docStartObs.observe(document, { childList: true, subtree: true });
              } catch (_) {
                docStartObs.observe(document.documentElement || document, { childList: true, subtree: true });
              }
              if (typeof document !== 'undefined' && document.addEventListener) {
                document.addEventListener('DOMContentLoaded', function() {
                  injectEarlyBlueThemeCss();
                  if (document.head) {
                    try {
                      docStartObs.disconnect();
                      docStartObs.observe(document.head, { childList: true, subtree: false });
                    } catch (_) {}
                  }
                }, { once: true });
              }
              setTimeout(function() {
                try { docStartObs.disconnect(); } catch (_) {}
              }, 8000);
            }
          } catch (_) {}
          if (typeof document !== 'undefined' && document.addEventListener) {
            document.addEventListener('DOMContentLoaded', injectEarlyBlueThemeCss, { once: true });
          }

          window.__tubeliteAdBlockEnabled = readAdBlockFlag();
          window.__tlIsWatchContainer = $watchFlag;

          // Block inline feed preview playback when "Playback in feeds" is OFF (or while Mini-Player is active)
          // and prevent unintentional pauses in Mini-Player or System PiP.
          try {
            if (!window.__tlMediaPausePatched && typeof HTMLMediaElement !== 'undefined' && HTMLMediaElement.prototype) {
              window.__tlMediaPausePatched = true;
              const origMediaPause = HTMLMediaElement.prototype.pause;
              const origMediaPlay = HTMLMediaElement.prototype.play;
              window.__tlOrigMediaPause = origMediaPause;
              window.__tlOrigMediaPlay = origMediaPlay;
              HTMLMediaElement.prototype.play = function() {
                try {
                  if (!window.__tlIsWatchContainer && !isWatchOrShortsRoute()) {
                    if (window.__tubeliteMiniActive || !readFeedAutoplayFlag()) {
                      this.autoplay = false;
                      origMediaPause.apply(this, []);
                      return Promise.resolve();
                    }
                  }
                  if (isWatchOrShortsRoute() &&
                      window.__tlUserPausedWatchKey &&
                      window.__tlUserPausedWatchKey === location.href &&
                      (this.currentTime || 0) >= 0.25 &&
                      !window.__tlWatchMiniActive &&
                      !window.__tlPipActive &&
                      !window.__tlIsAdShowing &&
                      !this.ended &&
                      (Date.now() - (window.__tlExplicitPlayTapAt || 0)) > 1500) {
                    return Promise.resolve();
                  }
                } catch (_) {}
                return origMediaPlay.apply(this, arguments);
              };
              HTMLMediaElement.prototype.pause = function() {
                try {
                  const now = Date.now();
                  const actionProtected = now < (window.__tlProtectPlaybackUntil || 0) &&
                    (now - (window.__tlExplicitPauseBtnAt || 0)) > 1200;
                  if ((window.__tlWatchMiniActive || window.__tlPipActive || actionProtected) &&
                      !window.__tlPipAllowPause &&
                      !window.__tlPipUserPaused &&
                      !this.ended) {
                    const inPlayer = this.closest && this.closest('#movie_player, .html5-video-player, #player-container-id');
                    if (inPlayer || window.__tlIsWatchContainer) return undefined;
                  }
                } catch (_) {}
                return origMediaPause.apply(this, arguments);
              };
            }
          } catch (_) {}

          // Ignore transient OS/Bluetooth pause callbacks right during Mini-Player or PiP transitions.
          try {
            if (navigator.mediaSession && typeof navigator.mediaSession.setActionHandler === 'function') {
              const origSetAction = navigator.mediaSession.setActionHandler.bind(navigator.mediaSession);
              navigator.mediaSession.setActionHandler = function(action, handler) {
                if (action === 'pause' && typeof handler === 'function') {
                  return origSetAction(action, function(details) {
                    if ((window.__tlWatchMiniActive || window.__tlPipActive) && !window.__tlPipUserPaused) {
                      if (Date.now() - (window.__tlPipChangedAt || 0) < 3500) return;
                    }
                    return handler.call(this, details);
                  });
                }
                return origSetAction(action, handler);
              };
            }
          } catch (_) {}

          if ($watchFlag) {
            try {
              const origHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');
              const origWebkitHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitHidden');
              const origVisDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');
              const origWebkitVisDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitVisibilityState');
              const origHasFocus = document.hasFocus;
              const shouldKeepVisible = function() {
                return !!(window.__tlWatchMiniActive || window.__tlPipActive);
              };
              Object.defineProperty(document, 'hidden', {
                configurable: true,
                get: function() {
                  if (shouldKeepVisible()) return false;
                  return origHiddenDesc && origHiddenDesc.get ? origHiddenDesc.get.call(document) : false;
                }
              });
              Object.defineProperty(document, 'webkitHidden', {
                configurable: true,
                get: function() {
                  if (shouldKeepVisible()) return false;
                  return origWebkitHiddenDesc && origWebkitHiddenDesc.get ? origWebkitHiddenDesc.get.call(document) : false;
                }
              });
              Object.defineProperty(document, 'visibilityState', {
                configurable: true,
                get: function() {
                  if (shouldKeepVisible()) return 'visible';
                  return origVisDesc && origVisDesc.get ? origVisDesc.get.call(document) : 'visible';
                }
              });
              Object.defineProperty(document, 'webkitVisibilityState', {
                configurable: true,
                get: function() {
                  if (shouldKeepVisible()) return 'visible';
                  return origWebkitVisDesc && origWebkitVisDesc.get ? origWebkitVisDesc.get.call(document) : 'visible';
                }
              });
              Object.defineProperty(document, 'hasFocus', {
                configurable: true,
                value: function() {
                  if (shouldKeepVisible()) return true;
                  return typeof origHasFocus === 'function' ? origHasFocus.call(document) : true;
                }
              });
              const blockHideEv = function(e) {
                if (shouldKeepVisible()) e.stopImmediatePropagation();
              };
              document.addEventListener('visibilitychange', blockHideEv, true);
              document.addEventListener('webkitvisibilitychange', blockHideEv, true);
              document.addEventListener('freeze', blockHideEv, true);
              window.addEventListener('freeze', blockHideEv, true);
              window.addEventListener('pagehide', blockHideEv, true);
              window.addEventListener('blur', blockHideEv, true);
              window.addEventListener('focusout', blockHideEv, true);
            } catch (_) {}

            // Simulated Fullscreen inside Watch WebView: keeps <video> inside Chromium compositor
            // instead of detaching to an un-zoomable native SurfaceView, so pinch-to-zoom & pan work smoothly.
            try {
              if (!window.__tlSimFsInstalled) {
                window.__tlSimFsInstalled = true;
                window.__tlFakeFsEl = null;
                const origFsElDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'fullscreenElement');
                const origWebkitFsElDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitFullscreenElement');
                const origMozFsElDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'mozFullScreenElement');
                const origIsFsDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'fullscreen');
                const origWebkitIsFsDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitIsFullScreen');
                const origExitFs = Document.prototype.exitFullscreen;
                const origWebkitExitFs = Document.prototype.webkitExitFullscreen;
                const origMozCancelFs = Document.prototype.mozCancelFullScreen;

                function emitFullscreenChange(targetEl) {
                  const fire = function() {
                    try {
                      document.dispatchEvent(new Event('fullscreenchange', { bubbles: true }));
                      document.dispatchEvent(new Event('webkitfullscreenchange', { bubbles: true }));
                      if (targetEl && typeof targetEl.dispatchEvent === 'function') {
                        targetEl.dispatchEvent(new Event('fullscreenchange', { bubbles: true }));
                        targetEl.dispatchEvent(new Event('webkitfullscreenchange', { bubbles: true }));
                      }
                      window.dispatchEvent(new Event('resize'));
                    } catch (_) {}
                  };
                  setTimeout(fire, 0);
                  setTimeout(function() {
                    try { window.dispatchEvent(new Event('resize')); } catch (_) {}
                  }, 200);
                }

                window.__tlEnterSimulatedFullscreen = function(el) {
                  const fsTarget = (el && el.nodeType === 1)
                    ? (el.closest('#player-container-id, .player-container') ||
                       (el.tagName === 'VIDEO'
                         ? (el.closest('#movie_player, .html5-video-player, ytm-player') || el)
                         : el))
                    : (document.querySelector('#player-container-id, .player-container, #movie_player, .html5-video-player') || document.documentElement);
                  window.__tlFakeFsEl = fsTarget;
                  try {
                    const bridge = window.TubeLiteBridge;
                    if (bridge && typeof bridge.setSimulatedFullscreen === 'function') {
                      bridge.setSimulatedFullscreen(true);
                    }
                  } catch (_) {}
                  emitFullscreenChange(fsTarget);
                  return Promise.resolve();
                };

                window.__tlExitSimulatedFullscreen = function() {
                  const prev = window.__tlFakeFsEl;
                  window.__tlFakeFsEl = null;
                  try {
                    const realFs = origFsElDesc && origFsElDesc.get ? origFsElDesc.get.call(document) : null;
                    if (realFs && typeof origExitFs === 'function') {
                      origExitFs.call(document).catch(function() {});
                    }
                  } catch (_) {}
                  try {
                    const bridge = window.TubeLiteBridge;
                    if (bridge && typeof bridge.setSimulatedFullscreen === 'function') {
                      bridge.setSimulatedFullscreen(false);
                    }
                  } catch (_) {}
                  emitFullscreenChange(prev);
                  return Promise.resolve();
                };

                Object.defineProperty(Document.prototype, 'fullscreenElement', {
                  configurable: true,
                  get: function() {
                    if (window.__tlFakeFsEl) return window.__tlFakeFsEl;
                    return origFsElDesc && origFsElDesc.get ? origFsElDesc.get.call(this) : null;
                  }
                });
                Object.defineProperty(Document.prototype, 'webkitFullscreenElement', {
                  configurable: true,
                  get: function() {
                    if (window.__tlFakeFsEl) return window.__tlFakeFsEl;
                    return origWebkitFsElDesc && origWebkitFsElDesc.get ? origWebkitFsElDesc.get.call(this) : null;
                  }
                });
                if (origMozFsElDesc) {
                  Object.defineProperty(Document.prototype, 'mozFullScreenElement', {
                    configurable: true,
                    get: function() {
                      if (window.__tlFakeFsEl) return window.__tlFakeFsEl;
                      return origMozFsElDesc.get ? origMozFsElDesc.get.call(this) : null;
                    }
                  });
                }
                Object.defineProperty(Document.prototype, 'fullscreen', {
                  configurable: true,
                  get: function() {
                    if (window.__tlFakeFsEl) return true;
                    return origIsFsDesc && origIsFsDesc.get ? origIsFsDesc.get.call(this) : false;
                  }
                });
                Object.defineProperty(Document.prototype, 'webkitIsFullScreen', {
                  configurable: true,
                  get: function() {
                    if (window.__tlFakeFsEl) return true;
                    return origWebkitIsFsDesc && origWebkitIsFsDesc.get ? origWebkitIsFsDesc.get.call(this) : false;
                  }
                });

                const origReqFs = Element.prototype.requestFullscreen;
                const origWebkitReqFs = Element.prototype.webkitRequestFullscreen || Element.prototype.webkitRequestFullScreen;
                const origMozReqFs = Element.prototype.mozRequestFullScreen;
                const reqInterceptor = function(origFn) {
                  return function() {
                    if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setSimulatedFullscreen === 'function') {
                      return window.__tlEnterSimulatedFullscreen(this);
                    }
                    return typeof origFn === 'function' ? origFn.apply(this, arguments) : Promise.resolve();
                  };
                };
                if (origReqFs) Element.prototype.requestFullscreen = reqInterceptor(origReqFs);
                if (Element.prototype.webkitRequestFullscreen) Element.prototype.webkitRequestFullscreen = reqInterceptor(origWebkitReqFs);
                if (Element.prototype.webkitRequestFullScreen) Element.prototype.webkitRequestFullScreen = reqInterceptor(origWebkitReqFs);
                if (origMozReqFs) Element.prototype.mozRequestFullScreen = reqInterceptor(origMozReqFs);

                if (typeof HTMLVideoElement !== 'undefined' && HTMLVideoElement.prototype) {
                  const origVideoEnterFs = HTMLVideoElement.prototype.webkitEnterFullscreen;
                  HTMLVideoElement.prototype.webkitEnterFullscreen = function() {
                    if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setSimulatedFullscreen === 'function') {
                      return window.__tlEnterSimulatedFullscreen(this);
                    }
                    return typeof origVideoEnterFs === 'function' ? origVideoEnterFs.apply(this, arguments) : undefined;
                  };
                  const origVideoExitFs = HTMLVideoElement.prototype.webkitExitFullscreen;
                  HTMLVideoElement.prototype.webkitExitFullscreen = function() {
                    if (window.__tlFakeFsEl) return window.__tlExitSimulatedFullscreen();
                    return typeof origVideoExitFs === 'function' ? origVideoExitFs.apply(this, arguments) : undefined;
                  };
                }

                Document.prototype.exitFullscreen = function() {
                  if (window.__tlFakeFsEl) return window.__tlExitSimulatedFullscreen();
                  return typeof origExitFs === 'function' ? origExitFs.apply(this, arguments) : Promise.resolve();
                };
                if (origWebkitExitFs) {
                  Document.prototype.webkitExitFullscreen = function() {
                    if (window.__tlFakeFsEl) return window.__tlExitSimulatedFullscreen();
                    return origWebkitExitFs.apply(this, arguments);
                  };
                }
                if (origMozCancelFs) {
                  Document.prototype.mozCancelFullScreen = function() {
                    if (window.__tlFakeFsEl) return window.__tlExitSimulatedFullscreen();
                    return origMozCancelFs.apply(this, arguments);
                  };
                }
              }
            } catch (_) {}
          }

          injectPreconnectHints();
          document.addEventListener('DOMContentLoaded', function() {
            injectPreconnectHints();
            try {
              const pName = location.pathname || '';
              if (pName.startsWith('/watch') || pName.startsWith('/live') || location.href.indexOf('watch?v=') !== -1) {
                const p = document.querySelector('#movie_player');
                const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
                if (p && typeof p.playVideo === 'function') p.playVideo();
                if (v && v.paused && !v.ended) {
                  const pr = v.play();
                  if (pr && typeof pr.catch === 'function') pr.catch(function() {});
                }
              }
            } catch (_) {}
          }, { once: true });

          const AD_KEYS = [
            'adPlacements',
            'playerAds',
            'adSlots',
            'adBreakHeartbeatParams',
            'adBreakParams',
            'adRequestConfig'
          ];

          const AD_FETCH_TOKENS = [
            '/pagead/',
            '/api/stats/ads',
            '/youtubei/v1/player/ad_break',
            '/ptracking',
            '/get_midroll_info',
            'doubleclick.net',
            'googlesyndication.com',
            'googleadservices.com',
            'imasdk.googleapis.com'
          ];

          let earlyNotifyQueued = false;
          function notifySkippedEarly() {
            if (earlyNotifyQueued) return;
            earlyNotifyQueued = true;
            setTimeout(function() {
              earlyNotifyQueued = false;
              try {
                const bridge = window.TubeLiteBridge || window.TubeLiteMiniBridge;
                if (bridge && typeof bridge.notifyAdSkipped === 'function') {
                  bridge.notifyAdSkipped();
                }
              } catch (_) {}
            }, 0);
          }

          function stripAdPayload(obj, depth) {
            if (!obj || typeof obj !== 'object') return obj;
            if (!readAdBlockFlag()) return obj;
            const d = depth || 0;
            if (d > 4) return obj;
            if (Array.isArray(obj)) {
              for (let i = 0; i < obj.length; i++) {
                if (obj[i] && typeof obj[i] === 'object') {
                  stripAdPayload(obj[i], d + 1);
                }
              }
              return obj;
            }
            let stripped = false;
            for (let i = 0; i < AD_KEYS.length; i++) {
              const k = AD_KEYS[i];
              if (Object.prototype.hasOwnProperty.call(obj, k)) {
                const val = obj[k];
                if (Array.isArray(val)) {
                  if (val.length > 0) {
                    stripped = true;
                    try { obj[k] = []; } catch (_) {}
                  }
                } else if (val && typeof val === 'object') {
                  stripped = true;
                  try { delete obj[k]; } catch (_) { try { obj[k] = undefined; } catch (__) {} }
                } else if (typeof val === 'string' && val.length > 0) {
                  try { delete obj[k]; } catch (_) { try { obj[k] = undefined; } catch (__) {} }
                }
              }
            }
            try {
              if (obj.auxiliaryUi && obj.auxiliaryUi.messageRenderers && obj.auxiliaryUi.messageRenderers.bkaEnforcementMessageViewModel) {
                delete obj.auxiliaryUi.messageRenderers.bkaEnforcementMessageViewModel;
                stripped = true;
              }
              if (obj.playerResponse && typeof obj.playerResponse === 'object') {
                stripAdPayload(obj.playerResponse, d + 1);
              }
              if (obj.response && typeof obj.response === 'object') {
                stripAdPayload(obj.response, d + 1);
              }
              if (Array.isArray(obj.onResponseReceivedEndpoints)) {
                stripAdPayload(obj.onResponseReceivedEndpoints, d + 1);
              }
            } catch (_) {}
            if (stripped) {
              notifySkippedEarly();
            }
            return obj;
          }

          function maybeStripParsedJson(val) {
            if (!val || typeof val !== 'object' || !readAdBlockFlag()) return val;
            if (Array.isArray(val)) {
              if (val.length === 0 || val.length > 16) return val;
              for (let i = 0; i < val.length; i++) {
                const item = val[i];
                if (item && typeof item === 'object' &&
                    ('adPlacements' in item ||
                     'playerAds' in item ||
                     'adSlots' in item ||
                     'playerResponse' in item ||
                     'response' in item)) {
                  return stripAdPayload(val, 0);
                }
              }
              return val;
            }
            if ('adPlacements' in val ||
                'playerAds' in val ||
                'adSlots' in val ||
                'adBreakHeartbeatParams' in val ||
                'adBreakParams' in val ||
                'adRequestConfig' in val ||
                'playerResponse' in val ||
                'response' in val ||
                'auxiliaryUi' in val ||
                'onResponseReceivedEndpoints' in val) {
              return stripAdPayload(val, 0);
            }
            return val;
          }

          // Intercept ytInitialPlayerResponse and ytInitialData as soon as YouTube writes them.
          try {
            let cachedPlayerResp = stripAdPayload(window.ytInitialPlayerResponse, 0);
            Object.defineProperty(window, 'ytInitialPlayerResponse', {
              configurable: true,
              enumerable: true,
              get: function() { return cachedPlayerResp; },
              set: function(val) { cachedPlayerResp = stripAdPayload(val, 0); }
            });
          } catch (_) {}
          try {
            let cachedInitialData = stripAdPayload(window.ytInitialData, 0);
            Object.defineProperty(window, 'ytInitialData', {
              configurable: true,
              enumerable: true,
              get: function() { return cachedInitialData; },
              set: function(val) { cachedInitialData = stripAdPayload(val, 0); }
            });
          } catch (_) {}

          // Fast strip on JSON.parse and Response.prototype.json for player/ad responses (objects + arrays).
          try {
            const origParse = JSON.parse;
            JSON.parse = function(text, reviver) {
              const parsed = origParse.call(this, text, reviver);
              return maybeStripParsedJson(parsed);
            };
          } catch (_) {}

          try {
            if (typeof Response !== 'undefined' && Response.prototype && typeof Response.prototype.json === 'function') {
              const origJson = Response.prototype.json;
              Response.prototype.json = function() {
                return origJson.call(this).then(function(data) {
                  return maybeStripParsedJson(data);
                });
              };
            }
          } catch (_) {}

          // Short-circuit known ad/telemetry fetches cleanly with 200 `{}` so player never retries or stalls.
          try {
            if (typeof window.fetch === 'function') {
              const origFetch = window.fetch;
              window.fetch = function(input, init) {
                if (readAdBlockFlag()) {
                  let reqUrl = '';
                  try {
                    if (typeof input === 'string') reqUrl = input.toLowerCase();
                    else if (input && typeof input.url === 'string') reqUrl = input.url.toLowerCase();
                    else if (input && typeof input.href === 'string') reqUrl = input.href.toLowerCase();
                  } catch (_) {}
                  if (reqUrl) {
                    for (let i = 0; i < AD_FETCH_TOKENS.length; i++) {
                      const tok = AD_FETCH_TOKENS[i];
                      if (reqUrl.indexOf(tok) !== -1) {
                        notifySkippedEarly();
                        if (typeof Response !== 'undefined') {
                          return Promise.resolve(new Response('{}', {
                            status: 200,
                            statusText: 'OK',
                            headers: { 'Content-Type': 'application/json' }
                          }));
                        }
                      }
                    }
                  }
                }
                return origFetch.apply(this, arguments);
              };
            }
          } catch (_) {}

          // Short-circuit XHR ad requests cleanly while preserving all original open() arguments.
          try {
            if (typeof XMLHttpRequest !== 'undefined' && XMLHttpRequest.prototype) {
              const origXhrOpen = XMLHttpRequest.prototype.open;
              XMLHttpRequest.prototype.open = function(method, url) {
                const args = Array.prototype.slice.call(arguments);
                let targetUrl = typeof url === 'string'
                  ? url
                  : (url && typeof url.href === 'string' ? url.href : (url ? String(url) : ''));
                if (targetUrl && readAdBlockFlag()) {
                  const low = targetUrl.toLowerCase();
                  for (let i = 0; i < AD_FETCH_TOKENS.length; i++) {
                    if (low.indexOf(AD_FETCH_TOKENS[i]) !== -1) {
                      notifySkippedEarly();
                      targetUrl = 'data:application/json,{}';
                      break;
                    }
                  }
                }
                args[1] = targetUrl;
                return origXhrOpen.apply(this, args);
              };
            }
          } catch (_) {}
        })();
        """.trimIndent()
    }

    /**
     * Syncs local no-sign-in subscribed channel keys into the WebView so YouTube's
     * Subscribe button immediately reflects "Subscribed" / "Subscribe".
     */
    fun buildSyncSubscriptionsScript(subscribedKeys: Collection<String>): String {
        val jsonArray = JSONArray(subscribedKeys).toString()
        return """
        (function() {
          window.__tubeliteSubscribedKeys = $jsonArray;
          if (typeof window.__tubeliteSyncSubscribeButtons === 'function') {
            window.__tubeliteSyncSubscribeButtons();
          }
        })();
        """.trimIndent()
    }

    /**
     * Syncs the persisted Not Interested profile (disliked video IDs, channels, and topic tokens)
     * into the active WebView and immediately re-filters visible Home/Search/Up Next cards.
     */
    fun buildSyncNotInterestedProfileScript(profile: NotInterestedProfile): String {
        val json = profile.toJsonString()
        return """
        (function() {
          try {
            window.__tubeliteNotInterestedProfile = $json;
            window.__tlNiProfileVersion = (window.__tlNiProfileVersion || 0) + 1;
            try { window.localStorage.setItem('__tl_ni_profile', JSON.stringify(window.__tubeliteNotInterestedProfile)); } catch (_) {}
            if (typeof window.__tubeliteApplyNotInterestedFilter === 'function') {
              window.__tubeliteApplyNotInterestedFilter();
            }
          } catch (_) {}
        })();
        """.trimIndent()
    }

    /**
     * Restores a dismissed card when the user taps Undo and re-syncs the reverted profile.
     */
    fun buildRestoreNotInterestedCardScript(videoId: String, profile: NotInterestedProfile): String {
        val safeId = NotInterestedProfile.escapeJson(videoId)
        val json = profile.toJsonString()
        return """
        (function() {
          try {
            const targetId = $safeId;
            window.__tubeliteNotInterestedProfile = $json;
            window.__tlNiProfileVersion = (window.__tlNiProfileVersion || 0) + 1;
            try { window.localStorage.setItem('__tl_ni_profile', JSON.stringify(window.__tubeliteNotInterestedProfile)); } catch (_) {}
            if (targetId) {
              document.querySelectorAll('[data-tl-ni-vid]').forEach(el => {
                if (el.getAttribute('data-tl-ni-vid') === targetId) {
                  el.removeAttribute('data-tl-not-interested');
                  el.removeAttribute('data-tl-ni-vid');
                  el.removeAttribute('data-tl-ni-sig');
                  el.style.removeProperty('display');
                }
              });
            }
            if (typeof window.__tubeliteApplyNotInterestedFilter === 'function') {
              window.__tubeliteApplyNotInterestedFilter();
            }
          } catch (_) {}
        })();
        """.trimIndent()
    }

    /**
     * Tells the main WebView whether the floating mini-player is active so feed previews
     * abort immediately instead of competing for Android AudioFocus or hardware decoders.
     */
    fun buildSetMiniPlayerActiveScript(active: Boolean): String {
        val flag = if (active) "true" else "false"
        return """
        (function() {
          window.__tubeliteMiniActive = $flag;
          if ($flag) {
            try {
              document.querySelectorAll('video').forEach(v => {
                v.autoplay = false;
                if (!v.paused) {
                  if (typeof window.__tlOrigMediaPause === 'function') {
                    window.__tlOrigMediaPause.call(v);
                  } else {
                    v.pause();
                  }
                }
              });
            } catch (_) {}
            if (typeof window.__tubeliteEnforceFeedPlayback === 'function') {
              window.__tubeliteEnforceFeedPlayback();
            }
          }
        })();
        """.trimIndent()
    }

    /**
     * Generates the full injected JavaScript payload with a throttled MutationObserver,
     * duplicate-work guards, CSS cosmetic filters, auto ad skipping, playback settings,
     * and SPA route sync.
     */
    fun buildInjectionScript(
        isDarkTheme: Boolean,
        settings: AppSettings,
        isWatchWebView: Boolean = false
    ): String {
        val adBlockJsFlag = if (settings.adBlockEnabled) "true" else "false"
        val hideShortsJsFlag = if (settings.hideShortsEnabled) "true" else "false"
        val feedAutoplayJsFlag = if (settings.playbackInFeedsEnabled) "true" else "false"
        val cleanPlayerJsFlag = if (settings.cleanPlayerEnabled) "true" else "false"
        val loopJsFlag = if (settings.loopVideoEnabled) "true" else "false"
        val captionsJsFlag = if (settings.autoCaptionsEnabled) "true" else "false"
        val watchContainerFlag = if (isWatchWebView) "true" else "false"
        val defaultSpeed = settings.defaultPlaybackSpeed.coerceIn(0.25f, 2.0f)
        val bgHex = if (isDarkTheme) "#0E1520" else "#E4EEFF"
        val surfaceHex = if (isDarkTheme) "#141E2C" else "#EDF4FF"
        val elevatedHex = if (isDarkTheme) "#1A2638" else "#DCEBFF"
        val chipBg = if (isDarkTheme) "rgba(110, 168, 229, 0.14)" else "rgba(13, 110, 253, 0.13)"
        val chipSelectedBg = if (isDarkTheme) "#3F6FA6" else "#0D6EFD"
        val borderColor = if (isDarkTheme) "rgba(110, 149, 199, 0.22)" else "rgba(13, 110, 253, 0.20)"
        val textHex = if (isDarkTheme) "#EBF2FA" else "#0B1930"
        val subTextHex = if (isDarkTheme) "#9BB0CA" else "#445D85"

        val shellBgHex = bgHex

        return """
        (function() {
          window.__tubeliteAdBlockEnabled = $adBlockJsFlag;
          window.__tlIsWatchContainer = $watchContainerFlag;
          try {
            window.localStorage.setItem('__tl_adblock', '$adBlockJsFlag');
            window.localStorage.setItem('__tl_feed_autoplay', '$feedAutoplayJsFlag');
            if (!window.__tubeliteNotInterestedProfile) {
              const savedNi = window.localStorage.getItem('__tl_ni_profile');
              if (savedNi) {
                window.__tubeliteNotInterestedProfile = JSON.parse(savedNi);
              }
            }
          } catch (_) {}
          window.__tubeliteSettings = {
            hideShorts: $hideShortsJsFlag,
            playbackInFeeds: $feedAutoplayJsFlag,
            cleanPlayer: $cleanPlayerJsFlag,
            loopVideo: $loopJsFlag,
            autoCaptions: $captionsJsFlag,
            defaultSpeed: $defaultSpeed
          };

          const root = document.documentElement;
          root.setAttribute('data-tubelite-adblock', '$adBlockJsFlag');
          root.setAttribute('data-tubelite-hide-shorts', '$hideShortsJsFlag');
          root.setAttribute('data-tubelite-feed-autoplay', '$feedAutoplayJsFlag');
          root.setAttribute('data-tubelite-clean-player', '$cleanPlayerJsFlag');

          const STYLE_ID = 'tubelite-injected-style';
          const css = `
            /* Smooth scrolling, zero tap highlight/focus flash, zero 300ms click delay, and cohesive blueish canvas */
            *, *:focus, *:focus-visible {
              outline: none !important;
              -webkit-tap-highlight-color: transparent !important;
            }
            html:not([data-tubelite-mini-watch="true"]):not([data-tubelite-pip="true"]):not([data-tubelite-landscape-watch="true"]),
            html:not([data-tubelite-mini-watch="true"]):not([data-tubelite-pip="true"]):not([data-tubelite-landscape-watch="true"]) body {
              background-color: $shellBgHex !important;
              color: $textHex !important;
              -webkit-tap-highlight-color: transparent;
              overscroll-behavior-y: contain;
            }
            html, body {
              -webkit-tap-highlight-color: transparent;
              overscroll-behavior-y: contain;
            }
            a,
            button,
            ytm-rich-item-renderer,
            ytm-video-with-context-renderer,
            ytm-compact-video-renderer,
            ytm-reel-item-renderer,
            ytm-shorts-lockup-view-model {
              touch-action: manipulation;
            }
            body {
              padding-bottom: 16px !important;
            }
            /* Hide Chromium native <video> poster play overlay and clamp mobile custom-control SVG size */
            video::-webkit-media-controls,
            video::-webkit-media-controls-enclosure,
            video::-webkit-media-controls-panel,
            video::-webkit-media-controls-overlay-play-button,
            video::-webkit-media-controls-start-playback-button {
              display: none !important;
              -webkit-appearance: none !important;
              opacity: 0 !important;
              pointer-events: none !important;
            }
            ytm-custom-control .player-control-play-pause-icon svg,
            .player-control-play-pause-icon svg {
              max-width: 72px !important;
              max-height: 72px !important;
            }

            /* Hide redundant mobile web bottom pivot bar so native BottomNavigationView is single */
            ytm-pivot-bar-renderer,
            .mobile-topbar-header-sign-in-button,
            ytm-mobile-topbar-renderer .topbar-menu-button-avatar-button,
            ytm-mealbar-promo-renderer,
            ytm-upsell-dialog-renderer,
            .upsell-dialog-renderer,
            .open-app-button,
            .ytm-open-app-button,
            a[href*="open_app"],
            ytm-statement-banner-renderer,
            ytm-background-promo-renderer[data-promo-type="sign_in"],
            tp-yt-paper-dialog ytd-enforcement-message-view-model,
            .yt-upsell-dialog-renderer,
            ytm-smart-app-banner-renderer,
            .smart-app-banner,
            ytm-cinematic-container-renderer.ad-showing {
              display: none !important;
              visibility: hidden !important;
              height: 0 !important;
              min-height: 0 !important;
              margin: 0 !important;
              padding: 0 !important;
              pointer-events: none !important;
            }

            /* Hide ad banners/overlays without collapsing .video-ads or .ytp-ad-module
               so YouTube's skip button mounts and remains clickable in the DOM */
            html[data-tubelite-adblock="true"] ytm-promoted-video-renderer,
            html[data-tubelite-adblock="true"] ytm-promoted-sparkles-web-renderer,
            html[data-tubelite-adblock="true"] ytm-promoted-sparkles-text-search-renderer,
            html[data-tubelite-adblock="true"] ytm-search-pyv-renderer,
            html[data-tubelite-adblock="true"] ytm-companion-ad-renderer,
            html[data-tubelite-adblock="true"] ytm-action-companion-ad-renderer,
            html[data-tubelite-adblock="true"] ytm-ad-slot-renderer,
            html[data-tubelite-adblock="true"] ytm-display-ad-renderer,
            html[data-tubelite-adblock="true"] ytm-in-feed-ad-layout-renderer,
            html[data-tubelite-adblock="true"] ytm-masthead-ad-renderer,
            html[data-tubelite-adblock="true"] ytm-brand-video-shelf-renderer,
            html[data-tubelite-adblock="true"] ytm-compact-promoted-item-renderer,
            html[data-tubelite-adblock="true"] ytm-engagement-panel-section-list-renderer[target-id="engagement-panel-ads"],
            html[data-tubelite-adblock="true"] ad-slot-renderer,
            html[data-tubelite-adblock="true"] ytd-ad-slot-renderer,
            html[data-tubelite-adblock="true"] ytd-in-feed-ad-layout-renderer,
            html[data-tubelite-adblock="true"] ytd-display-ad-renderer,
            html[data-tubelite-adblock="true"] ytd-promoted-sparkles-web-renderer,
            html[data-tubelite-adblock="true"] #masthead-ad,
            html[data-tubelite-adblock="true"] #player-ads,
            html[data-tubelite-adblock="true"] .ad-container,
            html[data-tubelite-adblock="true"] .ad-div,
            html[data-tubelite-adblock="true"] .ytp-ad-overlay-container,
            html[data-tubelite-adblock="true"] .ytp-ad-image-overlay,
            html[data-tubelite-adblock="true"] .ytp-ad-player-overlay-instream-info,
            html[data-tubelite-adblock="true"] .ytp-ad-player-overlay-layout,
            html[data-tubelite-adblock="true"] .ytm-ad-badge-renderer,
            html[data-tubelite-adblock="true"] ytm-reel-player-overlay-renderer .ad-badge {
              display: none !important;
              visibility: hidden !important;
              height: 0 !important;
              max-height: 0 !important;
              margin: 0 !important;
              padding: 0 !important;
              overflow: hidden !important;
            }

            /* Mask only active ad frames so real video first frame renders instantaneously */
            html[data-tubelite-adblock="true"] .html5-video-player.ad-showing video.html5-main-video,
            html[data-tubelite-adblock="true"] .html5-video-player.ad-interrupting video.html5-main-video,
            html[data-tubelite-adblock="true"] #movie_player.ad-showing video,
            html[data-tubelite-adblock="true"] #movie_player.ad-interrupting video {
              opacity: 0 !important;
            }

            /* Hide intrusive "Tap to unmute" / mute overlay pills over the video */
            .ytp-unmute,
            .ytp-unmute-inner,
            .ytp-unmute-box,
            .ytp-unmute-text,
            .ytp-unmute-icon,
            .ytp-unmute-animated,
            .ytm-unmute-overlay,
            .unmute-button,
            button.ytp-unmute,
            ytm-player-overlay-mute-button,
            button[aria-label="Tap to unmute" i],
            button[aria-label="Unmute" i][class*="unmute"] {
              display: none !important;
              visibility: hidden !important;
              opacity: 0 !important;
              pointer-events: none !important;
            }

            /* Minimized floating Watch card & System PiP: exact 16:9 top-left lock with zero WebView resize/reflow */
            html[data-tubelite-mini-watch="true"],
            html[data-tubelite-mini-watch="true"] body,
            html[data-tubelite-pip="true"],
            html[data-tubelite-pip="true"] body {
              margin: 0 !important;
              padding: 0 !important;
              overflow: hidden !important;
              background: #000000 !important;
            }
            html[data-tubelite-mini-watch="true"] ytm-mobile-topbar-renderer,
            html[data-tubelite-mini-watch="true"] ytm-pivot-bar-renderer,
            html[data-tubelite-mini-watch="true"] ytm-watch-metadata,
            html[data-tubelite-mini-watch="true"] ytm-slim-video-metadata-section-renderer,
            html[data-tubelite-mini-watch="true"] ytm-single-column-watch-next-results-renderer,
            html[data-tubelite-mini-watch="true"] ytm-item-section-renderer,
            html[data-tubelite-mini-watch="true"] ytm-engagement-panel-section-list-renderer,
            html[data-tubelite-mini-watch="true"] #below,
            html[data-tubelite-mini-watch="true"] .watch-below-the-player,
            html[data-tubelite-mini-watch="true"] .related-chips-slot-wrapper,
            html[data-tubelite-mini-watch="true"] .ytp-chrome-top,
            html[data-tubelite-mini-watch="true"] .ytp-chrome-bottom,
            html[data-tubelite-mini-watch="true"] .ytp-gradient-top,
            html[data-tubelite-mini-watch="true"] .ytp-gradient-bottom,
            html[data-tubelite-mini-watch="true"] .ytp-bezel,
            html[data-tubelite-mini-watch="true"] .ytp-spinner,
            html[data-tubelite-mini-watch="true"] .ytp-large-play-button,
            html[data-tubelite-mini-watch="true"] .ytp-ce-element,
            html[data-tubelite-mini-watch="true"] .ytp-cards-teaser,
            html[data-tubelite-mini-watch="true"] .ytm-autonav-bar,
            html[data-tubelite-mini-watch="true"] .ytp-ad-overlay-container,
            html[data-tubelite-mini-watch="true"] .ytp-ad-image-overlay,
            html[data-tubelite-mini-watch="true"] .player-controls-overlay,
            html[data-tubelite-mini-watch="true"] ytm-custom-control,
            html[data-tubelite-pip="true"] ytm-mobile-topbar-renderer,
            html[data-tubelite-pip="true"] ytm-pivot-bar-renderer,
            html[data-tubelite-pip="true"] ytm-watch-metadata,
            html[data-tubelite-pip="true"] ytm-slim-video-metadata-section-renderer,
            html[data-tubelite-pip="true"] ytm-single-column-watch-next-results-renderer,
            html[data-tubelite-pip="true"] ytm-item-section-renderer,
            html[data-tubelite-pip="true"] ytm-engagement-panel-section-list-renderer,
            html[data-tubelite-pip="true"] #below,
            html[data-tubelite-pip="true"] .watch-below-the-player,
            html[data-tubelite-pip="true"] .related-chips-slot-wrapper,
            html[data-tubelite-pip="true"] .ytp-chrome-top,
            html[data-tubelite-pip="true"] .ytp-chrome-bottom,
            html[data-tubelite-pip="true"] .ytp-gradient-top,
            html[data-tubelite-pip="true"] .ytp-gradient-bottom,
            html[data-tubelite-pip="true"] .ytp-bezel,
            html[data-tubelite-pip="true"] .ytp-spinner,
            html[data-tubelite-pip="true"] .ytp-large-play-button,
            html[data-tubelite-pip="true"] .ytp-ce-element,
            html[data-tubelite-pip="true"] .ytp-cards-teaser,
            html[data-tubelite-pip="true"] .ytm-autonav-bar,
            html[data-tubelite-pip="true"] .ytp-ad-overlay-container,
            html[data-tubelite-pip="true"] .ytp-ad-image-overlay,
            html[data-tubelite-pip="true"] .player-controls-overlay,
            html[data-tubelite-pip="true"] ytm-custom-control {
              display: none !important;
              visibility: hidden !important;
              opacity: 0 !important;
              pointer-events: none !important;
            }
            html[data-tubelite-mini-watch="true"] #player-container-id,
            html[data-tubelite-mini-watch="true"] .player-container,
            html[data-tubelite-mini-watch="true"] #player,
            html[data-tubelite-mini-watch="true"] #movie_player,
            html[data-tubelite-mini-watch="true"] .html5-video-player,
            html[data-tubelite-mini-watch="true"] .html5-video-container,
            html[data-tubelite-pip="true"] #player-container-id,
            html[data-tubelite-pip="true"] .player-container,
            html[data-tubelite-pip="true"] #player,
            html[data-tubelite-pip="true"] #movie_player,
            html[data-tubelite-pip="true"] .html5-video-player,
            html[data-tubelite-pip="true"] .html5-video-container {
              position: fixed !important;
              inset: auto !important;
              top: 0 !important;
              left: 0 !important;
              right: auto !important;
              bottom: auto !important;
              width: min(100vw, 177.78vh) !important;
              height: min(100vh, 56.25vw) !important;
              max-width: min(100vw, 177.78vh) !important;
              max-height: min(100vh, 56.25vw) !important;
              margin: 0 !important;
              padding: 0 !important;
              background: #000000 !important;
              z-index: 99999 !important;
            }
            html[data-tubelite-mini-watch="true"] video.html5-main-video,
            html[data-tubelite-mini-watch="true"] #movie_player video,
            html[data-tubelite-pip="true"] video.html5-main-video,
            html[data-tubelite-pip="true"] #movie_player video {
              position: fixed !important;
              inset: auto !important;
              top: 0 !important;
              left: 0 !important;
              right: auto !important;
              bottom: auto !important;
              width: min(100vw, 177.78vh) !important;
              height: min(100vh, 56.25vw) !important;
              object-fit: cover !important;
              background: #000000 !important;
            }

            /* Optional: Hide Shorts shelves, cards, chips, and search results completely */
            html[data-tubelite-hide-shorts="true"] ytm-reel-shelf-renderer,
            html[data-tubelite-hide-shorts="true"] reel-shelf-view-model,
            html[data-tubelite-hide-shorts="true"] ytm-shorts-lockup-view-model,
            html[data-tubelite-hide-shorts="true"] shorts-lockup-view-model,
            html[data-tubelite-hide-shorts="true"] ytm-reel-item-renderer,
            html[data-tubelite-hide-shorts="true"] ytm-reel-video-renderer,
            html[data-tubelite-hide-shorts="true"] a[href*="/shorts/"],
            html[data-tubelite-hide-shorts="true"] [data-tl-short-item="true"] {
              display: none !important;
              visibility: hidden !important;
              height: 0 !important;
              max-height: 0 !important;
              min-height: 0 !important;
              margin: 0 !important;
              padding: 0 !important;
              overflow: hidden !important;
              pointer-events: none !important;
            }

            /* Optional: Clean Player Mode hides end-screen overlays & paid badges */
            html[data-tubelite-clean-player="true"] .ytp-ce-element,
            html[data-tubelite-clean-player="true"] .ytp-cards-teaser,
            html[data-tubelite-clean-player="true"] .ytp-endscreen-content,
            html[data-tubelite-clean-player="true"] .ytm-autonav-bar,
            html[data-tubelite-clean-player="true"] .iv-branding,
            html[data-tubelite-clean-player="true"] .annotation {
              display: none !important;
              opacity: 0 !important;
              pointer-events: none !important;
            }

            /* Optional: Disable inline autoplay previews inside feeds */
            html[data-tubelite-feed-autoplay="false"] ytm-video-preview-renderer,
            html[data-tubelite-feed-autoplay="false"] .ytm-inline-playback-container,
            html[data-tubelite-feed-autoplay="false"] #inline-preview-player,
            html[data-tubelite-feed-autoplay="false"] #video-preview,
            html[data-tubelite-feed-autoplay="false"] ytm-media-item .player-controls-overlay,
            html[data-tubelite-feed-autoplay="false"] .video-preview-overlay,
            html[data-tubelite-feed-autoplay="false"] ytm-inline-player-renderer {
              display: none !important;
              visibility: hidden !important;
              pointer-events: none !important;
            }

            /* Hide mobile web topbar & loading progress bars so native TubeLite header is single and glitch-free */
            body > header,
            ytm-app > header,
            body > #header,
            ytm-app > #header,
            body > .header,
            ytm-app > .header,
            body > .header-container,
            ytm-app > .header-container,
            .topbar,
            #topbar,
            ytm-topbar,
            yt-topbar,
            ytm-header-bar,
            yt-header-bar,
            ytm-mobile-topbar-renderer,
            ytm-mobile-topbar-renderer *,
            yt-mobile-topbar-renderer,
            ytm-header-bar-renderer,
            ytm-header-bar-renderer *,
            tp-yt-app-header,
            #header-bar,
            #header-bar *,
            #masthead,
            #masthead-container,
            ytd-masthead,
            header#header-bar,
            header.mobile-topbar-header,
            header[role="banner"],
            .mobile-topbar-header,
            .mobile-topbar-header *,
            .mobile-topbar-header-background,
            .mobile-topbar-header-content,
            .ytm-topbar-header,
            ytm-topbar-header-background,
            .ytm-header-bar,
            .sticky-header,
            ytm-search-bar-renderer,
            ytm-searchbox,
            yt-searchbox,
            .ytSearchboxComponentHost,
            .ytSearchboxComponentInputBox,
            .search-bar-container,
            .searchbox-input-wrapper,
            ytm-mobile-topbar-renderer > header,
            .mobile-topbar-header-endpoint,
            ytm-app-promo-banner-renderer,
            yt-page-navigation-progress,
            yt-page-navigation-progress #progress,
            ytm-navigation-progress-bar,
            ytm-navigation-progress-bar #progress,
            #progress.yt-page-navigation-progress,
            ytm-app > #progress,
            .skeleton-header,
            .skeleton-topbar,
            .rich-grid-skeleton-header,
            .chip-bar-skeleton,
            .watch-skeleton-header {
              display: none !important;
              visibility: hidden !important;
              position: fixed !important;
              top: -9999px !important;
              height: 0 !important;
              min-height: 0 !important;
              max-height: 0 !important;
              margin: 0 !important;
              padding: 0 !important;
              overflow: hidden !important;
              opacity: 0 !important;
              box-shadow: none !important;
              pointer-events: none !important;
            }
            /* Collapse reserved top padding left behind by the hidden web header */
            ytm-app,
            #app,
            .page-container,
            ytm-browse,
            ytm-search {
              padding-top: 0 !important;
              margin-top: 0 !important;
            }
            ytm-feed-filter-chip-bar-renderer,
            .chip-bar-container,
            .feed-filter-chip-bar-container,
            ytm-chip-bar-renderer,
            .rich-grid-chip-bar-wrapper,
            .chip-bar-wrapper,
            yt-chip-cloud-renderer,
            ytm-related-chip-cloud-renderer,
            ytm-search-sub-menu-renderer,
            yt-search-sub-menu-renderer,
            [class*="chip-bar" i],
            [class*="filter-chip" i],
            [class*="sub-menu" i],
            [class*="subheader" i],
            [class*="sub-header" i] {
              top: 0 !important;
              background-color: $bgHex !important;
              background-image: none !important;
              box-shadow: none !important;
              border-bottom-color: transparent !important;
            }
            tp-yt-paper-spinner,
            tp-yt-paper-spinner-lite,
            .ytm-spinner,
            .spinner {
              --paper-spinner-color: #0D6EFD !important;
              --paper-spinner-layer-1-color: #0D6EFD !important;
              --paper-spinner-layer-2-color: #389BFF !important;
              border-color: rgba(13, 110, 253, 0.20) !important;
              border-top-color: #0D6EFD !important;
            }
            .sticky-player,
            #player-container-id {
              top: 0 !important;
            }

            /* Immersive Landscape Watch Mode (device rotated to landscape on Watch page) */
            html[data-tubelite-landscape-watch="true"],
            html[data-tubelite-landscape-watch="true"] body {
              margin: 0 !important;
              padding: 0 !important;
              width: 100vw !important;
              height: 100vh !important;
              overflow: hidden !important;
              background: #000000 !important;
            }
            html[data-tubelite-landscape-watch="true"] ytm-watch-metadata,
            html[data-tubelite-landscape-watch="true"] ytm-slim-video-metadata-section-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-single-column-watch-next-results-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-item-section-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-engagement-panel-section-list-renderer:not([visibility="ENGAGEMENT_PANEL_VISIBILITY_EXPANDED"]),
            html[data-tubelite-landscape-watch="true"] #below,
            html[data-tubelite-landscape-watch="true"] .watch-below-the-player,
            html[data-tubelite-landscape-watch="true"] .related-chips-slot-wrapper {
              visibility: hidden !important;
              pointer-events: none !important;
            }
            html[data-tubelite-landscape-watch="true"] #player-container-id,
            html[data-tubelite-landscape-watch="true"] .player-container {
              position: fixed !important;
              inset: 0 !important;
              top: 0 !important;
              left: 0 !important;
              width: 100vw !important;
              height: 100vh !important;
              max-width: 100vw !important;
              max-height: 100vh !important;
              margin: 0 !important;
              padding: 0 !important;
              overflow: hidden !important;
              background: #000000 !important;
              z-index: 9990 !important;
            }
            html[data-tubelite-landscape-watch="true"] #player,
            html[data-tubelite-landscape-watch="true"] #movie_player,
            html[data-tubelite-landscape-watch="true"] .html5-video-player,
            html[data-tubelite-landscape-watch="true"] ytm-player {
              position: absolute !important;
              inset: 0 !important;
              top: 0 !important;
              left: 0 !important;
              width: 100% !important;
              height: 100% !important;
              max-width: 100% !important;
              max-height: 100% !important;
              margin: 0 !important;
              padding: 0 !important;
              overflow: hidden !important;
              background: transparent !important;
              background-color: transparent !important;
              z-index: auto !important;
            }
            html[data-tubelite-landscape-watch="true"] .html5-video-container {
              position: absolute !important;
              inset: 0 !important;
              width: 100% !important;
              height: 100% !important;
              overflow: visible !important;
              z-index: 1 !important;
            }
            html[data-tubelite-landscape-watch="true"] video.html5-main-video,
            html[data-tubelite-landscape-watch="true"] #movie_player video,
            html[data-tubelite-landscape-watch="true"] ytm-player video {
              position: absolute !important;
              inset: 0 !important;
              top: 0 !important;
              left: 0 !important;
              width: 100% !important;
              height: 100% !important;
              max-width: none !important;
              max-height: none !important;
              object-fit: contain !important;
              background: #000000 !important;
              z-index: 1 !important;
            }
            html[data-tubelite-landscape-watch="true"] #player-control-overlay,
            html[data-tubelite-landscape-watch="true"] yt-player-controls-overlay,
            html[data-tubelite-landscape-watch="true"] ytm-player-controls-overlay,
            html[data-tubelite-landscape-watch="true"] ytm-watch .player-controls-overlay,
            html[data-tubelite-landscape-watch="true"] #player-container-id .player-controls-overlay {
              position: fixed !important;
              inset: 0 !important;
              top: 0 !important;
              left: 0 !important;
              right: 0 !important;
              bottom: 0 !important;
              width: 100vw !important;
              height: 100vh !important;
              max-width: 100vw !important;
              max-height: 100vh !important;
              z-index: 9999 !important;
            }
            html[data-tubelite-landscape-watch="true"] ytm-custom-control,
            html[data-tubelite-landscape-watch="true"] #player-control-container,
            html[data-tubelite-landscape-watch="true"] .player-controls-content {
              z-index: 9999 !important;
            }
            html[data-tubelite-landscape-watch="true"] #movie_player .ytp-chrome-top,
            html[data-tubelite-landscape-watch="true"] #movie_player .ytp-chrome-bottom,
            html[data-tubelite-landscape-watch="true"] .ytp-chrome-top,
            html[data-tubelite-landscape-watch="true"] .ytp-chrome-bottom {
              z-index: 9999 !important;
            }
            html[data-tubelite-landscape-watch="true"] #movie_player .ytp-gradient-top,
            html[data-tubelite-landscape-watch="true"] #movie_player .ytp-gradient-bottom,
            html[data-tubelite-landscape-watch="true"] #movie_player .ytp-bezel,
            html[data-tubelite-landscape-watch="true"] .ytp-bezel {
              z-index: 9998 !important;
              pointer-events: none !important;
            }
            html[data-tubelite-locked="true"] #player-control-overlay,
            html[data-tubelite-locked="true"] ytm-custom-control,
            html[data-tubelite-locked="true"] ytm-player-controls-overlay,
            html[data-tubelite-locked="true"] yt-player-controls-overlay,
            html[data-tubelite-locked="true"] .player-controls-overlay,
            html[data-tubelite-locked="true"] .player-controls-content,
            html[data-tubelite-locked="true"] #movie_player .ytp-chrome-top,
            html[data-tubelite-locked="true"] #movie_player .ytp-chrome-bottom,
            html[data-tubelite-locked="true"] #movie_player .ytp-gradient-top,
            html[data-tubelite-locked="true"] #movie_player .ytp-gradient-bottom,
            html[data-tubelite-locked="true"] #movie_player .ytp-bezel {
              opacity: 0 !important;
              visibility: hidden !important;
              pointer-events: none !important;
            }
            html[data-tubelite-landscape-watch="true"] c3-overlay,
            html[data-tubelite-landscape-watch="true"] bottom-sheet-container,
            html[data-tubelite-landscape-watch="true"] .bottom-sheet-container,
            html[data-tubelite-landscape-watch="true"] .ytm-bottom-sheet-container,
            html[data-tubelite-landscape-watch="true"] ytm-bottom-sheet-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-popup-container,
            html[data-tubelite-landscape-watch="true"] yt-bottom-sheet-layout,
            html[data-tubelite-landscape-watch="true"] yt-sheet-view-model,
            html[data-tubelite-landscape-watch="true"] yt-bottom-sheet-view-model,
            html[data-tubelite-landscape-watch="true"] yt-contextual-sheet-layout,
            html[data-tubelite-landscape-watch="true"] ytm-dialog-container,
            html[data-tubelite-landscape-watch="true"] yt-dialog-view-model,
            html[data-tubelite-landscape-watch="true"] tp-yt-iron-dropdown,
            html[data-tubelite-landscape-watch="true"] tp-yt-paper-dialog,
            html[data-tubelite-landscape-watch="true"] ytm-menu-popup-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-engagement-panel-section-list-renderer[visibility="ENGAGEMENT_PANEL_VISIBILITY_EXPANDED"],
            html[data-tubelite-landscape-watch="true"] .ytp-popup,
            html[data-tubelite-landscape-watch="true"] .ytp-settings-menu {
              z-index: 10005 !important;
              pointer-events: auto !important;
              max-height: calc(100vh - 16px) !important;
              max-height: calc(100dvh - 16px) !important;
              overflow-y: auto !important;
            }
            ytm-bottom-sheet-renderer,
            yt-bottom-sheet-layout,
            yt-sheet-view-model,
            yt-bottom-sheet-view-model,
            yt-contextual-sheet-layout,
            ytm-dialog-container,
            tp-yt-paper-dialog[opened],
            ytm-menu-popup-renderer,
            .ytp-popup,
            .ytp-settings-menu,
            .bottom-sheet-layout-content-wrapper,
            .yt-spec-bottom-sheet-layout__content,
            .ytm-bottom-sheet-layout,
            .yt-spec-bottom-sheet-layout,
            ytm-bottom-sheet-list-renderer,
            ytm-option-list-renderer,
            ytm-select,
            yt-list-view-model,
            .menu-content,
            .bottom-sheet-media-menu,
            .dialog-container,
            .ytp-panel,
            .ytp-panel-menu,
            [role="dialog"],
            [role="menu"],
            [role="listbox"] {
              touch-action: pan-y !important;
              overflow-y: auto !important;
              overscroll-behavior: contain !important;
              -webkit-overflow-scrolling: touch !important;
            }
            .bottom-sheet-layout-content-wrapper,
            .yt-spec-bottom-sheet-layout__content,
            ytm-bottom-sheet-list-renderer,
            ytm-option-list-renderer,
            yt-list-view-model,
            .menu-content,
            .bottom-sheet-media-menu,
            .ytp-panel,
            .ytp-panel-menu,
            [role="listbox"] {
              max-height: calc(86vh - 40px) !important;
              max-height: calc(86dvh - 40px) !important;
              min-height: 0 !important;
              padding-bottom: 32px !important;
              box-sizing: border-box !important;
            }
            html[data-tubelite-landscape-watch="true"] .bottom-sheet-layout-content-wrapper,
            html[data-tubelite-landscape-watch="true"] .yt-spec-bottom-sheet-layout__content,
            html[data-tubelite-landscape-watch="true"] .ytm-bottom-sheet-layout,
            html[data-tubelite-landscape-watch="true"] .yt-spec-bottom-sheet-layout,
            html[data-tubelite-landscape-watch="true"] ytm-bottom-sheet-list-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-option-list-renderer,
            html[data-tubelite-landscape-watch="true"] ytm-select,
            html[data-tubelite-landscape-watch="true"] yt-contextual-sheet-layout,
            html[data-tubelite-landscape-watch="true"] yt-sheet-view-model,
            html[data-tubelite-landscape-watch="true"] yt-bottom-sheet-view-model,
            html[data-tubelite-landscape-watch="true"] yt-list-view-model,
            html[data-tubelite-landscape-watch="true"] .menu-content,
            html[data-tubelite-landscape-watch="true"] .bottom-sheet-media-menu,
            html[data-tubelite-landscape-watch="true"] .dialog-container,
            html[data-tubelite-landscape-watch="true"] .ytp-panel,
            html[data-tubelite-landscape-watch="true"] .ytp-panel-menu,
            html[data-tubelite-landscape-watch="true"] .ytp-settings-menu,
            html[data-tubelite-landscape-watch="true"] [role="dialog"],
            html[data-tubelite-landscape-watch="true"] [role="menu"],
            html[data-tubelite-landscape-watch="true"] [role="listbox"] {
              max-height: calc(100vh - 32px) !important;
              max-height: calc(100dvh - 32px) !important;
              min-height: 0 !important;
              padding-bottom: 36px !important;
              box-sizing: border-box !important;
              touch-action: pan-y !important;
              overflow-y: auto !important;
              overscroll-behavior: contain !important;
              -webkit-overflow-scrolling: touch !important;
            }

            /* Landscape video Zoom In / Zoom Out & Pan transform (keeps YouTube controls unscaled) */
            html[data-tubelite-zoom-active="true"] #player-container-id,
            html[data-tubelite-zoom-active="true"] .player-container,
            html[data-tubelite-zoom-active="true"] .html5-video-player,
            html[data-tubelite-zoom-active="true"] ytm-player,
            html[data-tubelite-zoom-active="true"] #movie_player {
              overflow: hidden !important;
            }
            html[data-tubelite-zoom-active="true"] .html5-video-container {
              position: absolute !important;
              inset: 0 !important;
              top: 0 !important;
              left: 0 !important;
              width: 100% !important;
              height: 100% !important;
              max-width: none !important;
              max-height: none !important;
              overflow: visible !important;
              transform-origin: center center !important;
              will-change: transform !important;
            }
            html[data-tubelite-zoom-active="true"] ytm-player video,
            html[data-tubelite-zoom-active="true"] #player-container-id video,
            html[data-tubelite-zoom-active="true"] .html5-video-player video.html5-main-video,
            html[data-tubelite-zoom-active="true"] #movie_player video,
            html[data-tubelite-zoom-active="true"] .player-container video {
              position: absolute !important;
              inset: 0 !important;
              top: 0 !important;
              left: 0 !important;
              width: 100% !important;
              height: 100% !important;
              max-width: none !important;
              max-height: none !important;
              object-fit: contain !important;
              transform-origin: center center !important;
              will-change: transform !important;
            }
            /* Subtle progress-bar highlight during native horizontal swipe scrub without locking ytm-custom-control */
            html[data-tubelite-native-scrub="true"] #movie_player .ytp-progress-bar-container,
            html[data-tubelite-native-scrub="true"] .ytm-progress-bar-line {
              opacity: 1 !important;
            }
            /* Prevent Chromium WebView scroll/touch-slop cancellation when dragging YouTube's time slider */
            .ytp-progress-bar-container,
            .ytp-progress-bar,
            .ytp-progress-bar-padding,
            ytm-progress-bar,
            .ytm-progress-bar,
            .ytm-progress-bar-line,
            .progress-bar-line,
            .ytProgressBarHost,
            .ytProgressBarLineProgressBar,
            .ytProgressBarLineProgressBarLine,
            .ytProgressBarPlayheadHost,
            .ytProgressBarPlayheadProgressBarPlayheadDot,
            .ytp-scrubber-container,
            .ytp-scrubber-button,
            [role="slider"],
            [class*="progress-bar" i],
            [class*="ProgressBar" i],
            [class*="scrubber" i] {
              touch-action: none !important;
              -webkit-user-select: none !important;
              user-select: none !important;
            }
            /* Reduce GPU overdraw & backdrop blur on Android 7+ / mid-tier devices for smooth playback & lower battery */
            #cinematics,
            ytm-ambient-light,
            .ytm-ambient-mode,
            [class*="ambient" i] canvas {
              display: none !important;
            }
            ytm-mobile-topbar-renderer,
            ytm-feed-filter-chip-bar-renderer,
            .player-controls-overlay,
            ytm-bottom-sheet-renderer,
            yt-bottom-sheet-layout {
              -webkit-backdrop-filter: none !important;
              backdrop-filter: none !important;
            }
            [data-tl-not-interested="true"] {
              display: none !important;
            }

            /* TubeLite Blue YouTube Web & Player Accent Theme (blueish feed/pages/sheets, pure black video player) */
            :root,
            html,
            body,
            ytm-app {
              --yt-spec-base-background: $bgHex !important;
              --yt-spec-brand-background-primary: $bgHex !important;
              --yt-spec-brand-background-secondary: $surfaceHex !important;
              --yt-spec-brand-background-solid: $bgHex !important;
              --yt-spec-raised-background: $surfaceHex !important;
              --yt-spec-menu-background: $elevatedHex !important;
              --yt-spec-inverted-background: $surfaceHex !important;
              --yt-spec-frosted-glass-background: $bgHex !important;
              --yt-spec-static-overlay-background-heavy: $surfaceHex !important;
              --yt-spec-general-background-a: $surfaceHex !important;
              --yt-spec-general-background-b: $bgHex !important;
              --yt-spec-general-background-c: $elevatedHex !important;
              --yt-spec-badge-chip-background: $chipBg !important;
              --yt-spec-additive-background: $chipBg !important;
              --yt-spec-button-chip-background-hover: $chipBg !important;
              --yt-spec-10-percent-layer: $borderColor !important;
              --yt-spec-text-primary: $textHex !important;
              --yt-spec-text-secondary: $subTextHex !important;
              --yt-spec-static-brand-red: #0D6EFD !important;
              --yt-spec-themed-red: #0D6EFD !important;
              --yt-spec-brand-button-background: #0D6EFD !important;
              --yt-spec-brand-icon-active: #0D6EFD !important;
              --yt-spec-red-indicator: #0D6EFD !important;
              --yt-spec-themed-blue: #0D6EFD !important;
              --yt-live-chat-sponsor-color: #0D6EFD !important;
            }

            ytm-app,
            #app,
            .page-container,
            ytm-watch {
              background-color: $shellBgHex !important;
              color: $textHex !important;
            }
            ytm-browse,
            ytm-search,
            ytm-single-column-browse-results-renderer,
            ytm-single-column-watch-next-results-renderer,
            ytm-section-list-renderer,
            ytm-item-section-renderer,
            ytm-rich-grid-renderer,
            ytm-feed-filter-chip-bar-renderer,
            .chip-bar-container,
            .feed-filter-chip-bar-container,
            ytm-watch-metadata,
            ytm-slim-video-metadata-section-renderer,
            ytm-slim-video-information-renderer,
            ytm-slim-owner-renderer,
            ytm-related-chip-cloud-renderer,
            #below,
            .watch-below-the-player {
              background-color: $bgHex !important;
              color: $textHex !important;
            }
            ytm-ghost-card-renderer,
            .ghost-card,
            .rich-grid-skeleton,
            .watch-skeleton,
            .video-skeleton,
            .metadata-skeleton,
            .shelf-skeleton,
            [class*="skeleton" i] {
              background-color: $surfaceHex !important;
              background-image: none !important;
            }

            ytm-feed-nudge-renderer,
            feed-nudge-view-model,
            .feed-nudge,
            ytm-empty-state-renderer,
            ytm-search-nudge-renderer,
            ytm-comments-entry-point-header-renderer,
            ytm-engagement-panel-section-list-renderer,
            ytm-playlist-panel-renderer,
            ytm-menu-popup-renderer,
            ytm-bottom-sheet-renderer,
            yt-bottom-sheet-layout,
            yt-sheet-view-model,
            yt-bottom-sheet-view-model,
            yt-contextual-sheet-layout,
            ytm-dialog-container,
            ytm-dialog,
            .dialog-container,
            tp-yt-paper-dialog {
              background-color: $surfaceHex !important;
              color: $textHex !important;
            }

            ytm-feed-nudge-renderer .feed-nudge-wrapper,
            feed-nudge-view-model > div,
            ytm-comments-entry-point-header-renderer .comments-entry-point-teaser,
            ytm-playlist-panel-renderer .header {
              background-color: $elevatedHex !important;
              border: 1px solid $borderColor !important;
              border-radius: 14px !important;
            }

            ytm-chip-cloud-chip-renderer,
            yt-chip-cloud-chip-renderer,
            chip-view-model {
              --yt-spec-badge-chip-background: $chipBg !important;
            }
            ytm-chip-cloud-chip-renderer[chip-style="STYLE_HOME_FILTER_ACTIVE"],
            ytm-chip-cloud-chip-renderer[selected] {
              background-color: $chipSelectedBg !important;
              color: #FFFFFF !important;
            }

            /* Video player strictly excluded from blueish background — keep pure black canvas & zero tint */
            #player-container-id,
            .player-container,
            #player,
            #movie_player,
            .html5-video-player,
            ytm-player,
            ytm-player-microformat-renderer {
              --yt-spec-base-background: #000000 !important;
              --yt-spec-static-brand-red: #0D6EFD !important;
              --yt-spec-themed-red: #0D6EFD !important;
              --yt-spec-brand-button-background: #0D6EFD !important;
              --yt-spec-brand-icon-active: #0D6EFD !important;
              --yt-spec-red-indicator: #0D6EFD !important;
              --yt-spec-themed-blue: #0D6EFD !important;
              background-color: #000000 !important;
            }

            #movie_player,
            #movie_player .html5-video-container,
            #movie_player video,
            ytm-player video,
            .html5-video-player video {
              filter: none !important;
            }

            #movie_player .html5-video-container,
            #movie_player video,
            ytm-player video,
            .html5-video-player video,
            ytm-custom-control,
            .player-controls-overlay,
            ytm-custom-control .player-controls-background,
            .player-controls-background-container,
            #movie_player .ytp-gradient-bottom,
            #movie_player .ytp-gradient-top {
              background-color: transparent !important;
            }

            /* Recolor red YouTube inline SVG logos, icons, and badges to vivid Blue */
            svg [fill="#ff0000" i],
            svg [fill="#f00" i],
            svg [fill="#ff0033" i],
            svg [fill="#cc0000" i],
            svg [fill="#e62117" i],
            svg [fill="red" i],
            svg [stop-color="#ff0000" i],
            svg [stop-color="#ff0033" i],
            svg [style*="#ff0000" i],
            svg [style*="#ff0033" i],
            svg [style*="rgb(255, 0, 0)" i],
            svg [style*="rgb(255, 0, 51)" i],
            ytm-feed-nudge-renderer svg [fill*="f00" i],
            feed-nudge-view-model svg [fill*="f00" i],
            .ytp-large-play-button-bg,
            .ytp-swatch-color,
            .ytp-swatch-background-color {
              fill: #0D6EFD !important;
            }

            /* Shift red YouTube raster/data-URI/canvas nudge & logo graphics cleanly to vivid Blue */
            ytm-feed-nudge-renderer img,
            feed-nudge-view-model img,
            .feed-nudge img,
            ytm-empty-state-renderer img,
            ytm-search-nudge-renderer img,
            ytm-message-renderer img,
            ytm-feed-nudge-renderer canvas,
            feed-nudge-view-model canvas,
            [class*="nudge" i] canvas,
            yt-animated-icon,
            [class*="nudge" i] img[src*="youtube" i],
            [class*="nudge" i] img[src*="yt_" i],
            [class*="nudge" i] img[src*="logo" i],
            [class*="nudge" i] img[src^="data:image/svg"],
            img[src*="gstatic.com/youtube" i],
            img[src*="youtube.com/img" i],
            img[src*="youtube.com/yts" i],
            img[src*="youtube_logo" i],
            img[src*="yt_logo" i],
            img[src*="promos/growth/yt" i],
            ytm-item-section-renderer img:not([src*="/vi/"]):not([src*="/vi_webp/"]):not([src*="ggpht.com"]):not([src*="googleusercontent.com"]) {
              filter: hue-rotate(218deg) saturate(1.18) !important;
            }

            /* Player scrubber, chaptered/played progress bar, loaded buffer & playhead dot in Blue */
            ytm-progress-bar,
            yt-progress-bar,
            .ytProgressBarHost {
              --yt-spec-static-brand-red: #0D6EFD !important;
              --yt-spec-themed-red: #0D6EFD !important;
              --yt-spec-brand-icon-active: #0D6EFD !important;
              --yt-spec-red-indicator: #0D6EFD !important;
            }
            #movie_player .ytp-play-progress,
            #movie_player .ytp-chapters-container .ytp-play-progress,
            #movie_player .ytp-swatch-background-color,
            .ytm-progress-bar-played,
            .progress-bar-played,
            .yt-spec-progress-bar__fill,
            .ytProgressBarLineProgressBarPlayed,
            .ytChapteredProgressBarChapteredPlayerBarFill,
            .ytProgressBarChaptersProgressBarPlayed,
            .ytProgressBarChapteredProgressBarPlayed,
            [class*="progress-bar-played" i],
            [class*="ProgressBarPlayed" i],
            [class*="ChapteredPlayerBarFill" i],
            [class*="Chapter" i] [class*="Played" i],
            [class*="Chapter" i] [class*="Fill" i]:not([class*="Loaded" i]):not([class*="Background" i]):not([class*="Track" i]):not([class*="Buffer" i]):not([class*="Hover" i]):not([class*="Preview" i]),
            ytm-progress-bar [class*="played" i],
            yt-progress-bar [class*="played" i],
            .ytProgressBarHost [class*="played" i],
            .ytProgressBarHost [class*="fill" i]:not([class*="Loaded" i]):not([class*="Background" i]):not([class*="Track" i]):not([class*="Buffer" i]):not([class*="Hover" i]):not([class*="Preview" i]),
            .resume-playback-progress-bar,
            ytm-thumbnail-overlay-resume-playback-renderer .resume-playback-progress-bar,
            ytm-thumbnail-overlay-resume-playback-renderer > div,
            #progress.ytd-thumbnail-overlay-resume-playback-renderer {
              background: linear-gradient(90deg, #0D6EFD 0%, #389BFF 100%) !important;
              background-image: linear-gradient(90deg, #0D6EFD 0%, #389BFF 100%) !important;
              background-color: #0D6EFD !important;
            }

            #movie_player .ytp-load-progress,
            .ytm-progress-bar-loaded,
            .progress-bar-loaded,
            .ytProgressBarLineProgressBarLoaded,
            [class*="progress-bar-loaded" i],
            [class*="ProgressBarLoaded" i] {
              background: rgba(255, 255, 255, 0.35) !important;
              background-color: rgba(255, 255, 255, 0.35) !important;
            }

            #movie_player .ytp-progress-list,
            .ytm-progress-bar-line,
            .progress-bar-line,
            .ytProgressBarLineProgressBarLine {
              background: rgba(255, 255, 255, 0.22) !important;
            }

            #movie_player .ytp-scrubber-button,
            #movie_player .ytp-scrubber-pull-indicator,
            .ytm-progress-bar-playhead-dot,
            .progress-bar-playhead-dot,
            .ytProgressBarPlayheadProgressBarPlayheadDot,
            [class*="playhead-dot" i],
            [class*="PlayheadDot" i] {
              background: #389BFF !important;
              background-color: #389BFF !important;
              border: 2px solid #FFFFFF !important;
              box-shadow: none !important;
            }
            .ytm-progress-bar-playhead-dot,
            .progress-bar-playhead-dot,
            .ytProgressBarPlayheadProgressBarPlayheadDot {
              width: 14px !important;
              height: 14px !important;
            }

            /* Crisp icons without transparent/translucent circular backdrop behind play/pause/resume button */
            ytm-custom-control .player-control-play-pause-icon,
            ytm-custom-control .player-controls-middle button,
            ytm-custom-control .player-controls-middle [role="button"],
            ytm-custom-control .player-controls-middle .icon-button,
            .icon-button.player-control-play-pause-icon,
            .reel-player-play-button,
            .ytp-large-play-button,
            ytm-custom-control .player-control-play-pause-icon > *,
            ytm-custom-control .player-controls-middle button > *,
            ytm-custom-control .player-control-play-pause-icon::before,
            ytm-custom-control .player-control-play-pause-icon::after,
            ytm-custom-control .player-controls-middle button::before,
            ytm-custom-control .player-controls-middle button::after,
            ytm-custom-control .player-controls-middle .yt-spec-touch-feedback-shape,
            ytm-custom-control .player-controls-middle yt-touch-feedback-shape {
              background: transparent !important;
              background-color: transparent !important;
              background-image: none !important;
              border: none !important;
              box-shadow: none !important;
              backdrop-filter: none !important;
              -webkit-backdrop-filter: none !important;
            }
            .player-control-play-pause-icon svg circle[fill*="rgba"],
            .player-control-play-pause-icon svg circle[fill*="rgb(0"],
            .player-control-play-pause-icon svg rect[fill*="rgba"],
            ytm-custom-control .player-controls-middle svg circle[fill*="rgba"],
            ytm-custom-control .player-controls-middle svg rect[fill*="rgba"],
            .player-control-play-pause-icon svg [fill-opacity],
            .reel-player-play-button svg circle[fill*="rgba"] {
              display: none !important;
              fill: transparent !important;
            }

            ytm-custom-control .player-controls-middle button,
            ytm-custom-control .player-control-play-pause-icon,
            ytm-custom-control .player-controls-middle .icon-button,
            ytm-custom-control .player-controls-top button,
            ytm-custom-control .player-controls-bottom button,
            ytm-custom-control .time-display,
            #movie_player .ytp-button,
            #movie_player .ytp-time-display,
            yt-player-controls-overlay button.yt-spec-button-shape-next {
              color: #60A5FA !important;
            }

            ytm-custom-control .player-controls-middle svg,
            ytm-custom-control .player-controls-top svg,
            ytm-custom-control .player-controls-bottom svg,
            .player-controls-overlay button svg,
            #movie_player .ytp-chrome-controls svg {
              color: #60A5FA !important;
              fill: currentColor !important;
            }

            #movie_player .ytp-autonav-toggle-button[aria-checked="true"]::after,
            .ytp-autonav-toggle-button[aria-checked="true"]::after,
            .ytp-menuitem[aria-checked="true"] .ytp-menuitem-toggle-checkbox,
            tp-yt-paper-toggle-button[checked] .toggle-button {
              background-color: #0D6EFD !important;
            }

            /* Live badges & active channel/subscribe indicators */
            ytm-thumbnail-overlay-time-status-renderer[overlay-style="LIVE"],
            .badge-style-type-live-now,
            .badge-style-type-live-now-alternate,
            [data-style="STYLE_HOME_FILTER_RED"] {
              background-color: #0D6EFD !important;
              color: #FFFFFF !important;
            }
          `;

          let styleEl = document.getElementById(STYLE_ID);
          if (!styleEl) {
            styleEl = document.createElement('style');
            styleEl.id = STYLE_ID;
            (document.head || root).appendChild(styleEl);
          } else if (document.head && styleEl.parentNode !== document.head) {
            document.head.appendChild(styleEl);
          }
          if (styleEl.textContent !== css) {
            styleEl.textContent = css;
          }

          if (document.head && !document.getElementById('tubelite-preconnect-hints')) {
            try {
              const marker = document.createElement('meta');
              marker.id = 'tubelite-preconnect-hints';
              document.head.appendChild(marker);
              const origins = ['https://i.ytimg.com', 'https://youtubei.googleapis.com', 'https://www.gstatic.com', 'https://www.youtube.com'];
              for (let i = 0; i < origins.length; i++) {
                const link = document.createElement('link');
                link.rel = 'preconnect';
                link.href = origins[i];
                link.crossOrigin = 'anonymous';
                document.head.appendChild(link);
              }
              const dnsLink = document.createElement('link');
              dnsLink.rel = 'dns-prefetch';
              dnsLink.href = 'https://redirector.googlevideo.com';
              document.head.appendChild(dnsLink);
            } catch (_) {}
          }

          if (window.__tubeliteInitialized) {
            if (typeof window.__tubeliteApplyPlayerSettings === 'function') {
              window.__tubeliteApplyPlayerSettings(false);
            }
            if (typeof window.__tubeliteSyncAll === 'function') {
              window.__tubeliteSyncAll();
            }
            return;
          }
          window.__tubeliteInitialized = true;

          let lastUrl = location.href;
          let lastTitle = '';
          let lastChannel = '';
          let lastPlaying = null;
          let lastBuffering = null;
          let lastMuted = null;
          let videoReadySentUrl = '';
          let adWasShowing = false;
          let savedMuted = false;
          let savedVolume = 1.0;
          let lastAppliedVideoSrc = '';
          let lastCaptionAttemptUrl = '';
          let lastSkipReportAt = 0;
          let lastProgressReportAt = 0;
          let ignoreStaleProgressUntil = 0;
          let pointerBarBlockUntil = 0;
          let scrubCommitHold = null;
          let scrubCommitHideTimer = null;
          let lastUnmutedVideoSrc = '';
          let lastSeekTarget = -1;
          let lastSeekAt = 0;
          let observedPlayer = null;
          let playerObserver = null;
          let rafPending = false;
          let throttleTimer = null;
          let kickstartWatchKey = '';
          let kickstartAttempts = 0;
          let lastKickstartAt = 0;
          let watchLoadStartedAt = Date.now();
          let userPausedWatchKey = '';
          let lastUserPlayerTapAt = 0;
          let lastExplicitPauseBtnAt = 0;
          let lastMediaSeekAt = 0;
          let lastDoubleTapSeekAt = 0;
          let prevPlayerTapAt = 0;
          let lastNonSeekPauseSetAt = 0;
          let seekResumePendingUntil = 0;
          let seekResumeTimer = null;
          let scrubberTouchActive = false;
          let lastRecolorAt = 0;
          let lastTimeUpdateCheckAt = 0;
          let lastVideoMenuOpen = null;
          let menuSurfaceInteractionAt = 0;
          let menuCloseGraceTimer = null;
          let lastControlsVisible = null;
          let controlsCheckTimers = [];
          let controlsObserver = null;
          let observedControlsSignature = '';

          const SKIP_SELECTORS = [
            '.ytp-skip-ad-button',
            '.ytp-ad-skip-button',
            '.ytp-ad-skip-button-modern',
            '.ytp-ad-skip-button-slot button',
            '.ytp-ad-skip-button-container button',
            'button.ytp-skip-ad-button__text',
            'button.ytp-ad-skip-button-text',
            '.ytp-ad-overlay-close-button',
            '.videoAdUiSkipButton',
            'ytm-ad-skip-button button',
            '[class*="skip-ad"] button',
            'button[id^="skip-button"]',
            'button[aria-label*="Skip ad" i]',
            'button[aria-label*="Skip" i].ytp-button'
          ];

          const DISMISS_POPUP_SELECTORS = [
            'ytm-mealbar-promo-renderer button[aria-label*="No thanks"]',
            'ytm-mealbar-promo-renderer button[aria-label*="Dismiss"]',
            'ytm-upsell-dialog-renderer button[aria-label*="Close"]',
            'ytm-upsell-dialog-renderer .dismiss-button',
            'yt-confirm-dialog-renderer #cancel-button button',
            'button[aria-label="Not now"]',
            'button[aria-label="No thanks"]',
            'button[aria-label="Dismiss"]'
          ];

          function isShortsRoute() {
            return (location.pathname || '').startsWith('/shorts');
          }

          function getActivePlayerAndVideo() {
            if (isShortsRoute()) {
              let activeVideo = null;
              const videos = queryAllDeep(
                document,
                'ytm-reel-video-renderer video, ytm-shorts-page video, shorts-page video, #shorts-player video, ytm-shorts-player video, video',
                false
              );
              const vh = window.innerHeight || 640;
              const midY = vh * 0.5;
              let bestScore = Infinity;
              for (let i = 0; i < videos.length; i++) {
                const v = videos[i];
                if (!v || !v.isConnected || v.ended) continue;
                const r = v.getBoundingClientRect();
                if (r.width < 40 || r.height < 40) continue;
                if (r.bottom <= 10 || r.top >= (vh - 10)) continue;
                const cy = (r.top + r.bottom) * 0.5;
                let score = Math.abs(cy - midY);
                if (v.readyState > 0) score -= 120;
                if (v.currentSrc) score -= 80;
                if (score < bestScore) {
                  bestScore = score;
                  activeVideo = v;
                }
              }
              const activeReel =
                (activeVideo && activeVideo.closest && activeVideo.closest('ytm-reel-video-renderer, .reel-video-in-sequence, .reel-video-in-sequence-new')) ||
                document.querySelector('ytm-reel-video-renderer[is-active]') ||
                document.querySelector('ytm-reel-video-renderer[data-active="true"]') ||
                document.querySelector('.reel-video-in-sequence[is-active], .reel-video-in-sequence-new[is-active]') ||
                document.querySelector('ytm-shorts-page ytm-reel-video-renderer');
              if (!activeVideo && activeReel) {
                activeVideo = activeReel.querySelector('video');
              }
              const candidatePlayers = [
                activeVideo && activeVideo.closest ? activeVideo.closest('#shorts-player, ytm-shorts-player, #movie_player, .html5-video-player') : null,
                activeReel ? activeReel.querySelector('#shorts-player, ytm-shorts-player, #movie_player, .html5-video-player') : null,
                document.querySelector('#shorts-player'),
                document.querySelector('ytm-shorts-player'),
                document.querySelector('#movie_player'),
                document.querySelector('.html5-video-player'),
                activeReel
              ];
              let activePlayer = null;
              for (let i = 0; i < candidatePlayers.length; i++) {
                const cp = candidatePlayers[i];
                if (cp && typeof cp.playVideo === 'function') {
                  activePlayer = cp;
                  break;
                }
              }
              if (!activePlayer) {
                for (let i = 0; i < candidatePlayers.length; i++) {
                  if (candidatePlayers[i]) {
                    activePlayer = candidatePlayers[i];
                    break;
                  }
                }
              }
              if (activePlayer || activeVideo) {
                return { player: activePlayer, video: activeVideo };
              }
            }
            const player =
              document.querySelector('#movie_player') ||
              document.querySelector('.html5-video-player');
            const video =
              (player && (player.querySelector('video.html5-main-video') || player.querySelector('video'))) ||
              document.querySelector('video.html5-main-video') ||
              (isDedicatedWatchPage() ? document.querySelector('video') : null);
            return { player, video };
          }

          function isElementVisible(el) {
            if (!el) return false;
            if (el.disabled) return false;
            const style = window.getComputedStyle ? window.getComputedStyle(el) : null;
            if (style && (style.display === 'none' || style.visibility === 'hidden')) return false;
            const rect = el.getBoundingClientRect ? el.getBoundingClientRect() : null;
            return !!(rect && rect.width > 0 && rect.height > 0);
          }

          function triggerRobustClick(btn) {
            try {
              const opts = { bubbles: true, cancelable: true, view: window };
              if (typeof PointerEvent === 'function') {
                btn.dispatchEvent(new PointerEvent('pointerdown', opts));
                btn.dispatchEvent(new PointerEvent('pointerup', opts));
              }
              btn.dispatchEvent(new MouseEvent('mousedown', opts));
              btn.dispatchEvent(new MouseEvent('mouseup', opts));
              btn.click();
              return true;
            } catch (_) {
              try {
                btn.click();
                return true;
              } catch (__) {
                return false;
              }
            }
          }

          function reportAdSkippedOnce() {
            const now = Date.now();
            if (now - lastSkipReportAt > 1800) {
              lastSkipReportAt = now;
              if (window.TubeLiteBridge) window.TubeLiteBridge.notifyAdSkipped();
            }
          }

          function isActiveAdState(player) {
            if (!player) return false;
            return player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting');
          }

          function restoreAfterAd(video) {
            adWasShowing = false;
            window.__tlIsAdShowing = false;
            lastSeekTarget = -1;
            lastSeekAt = 0;
            if (!video) return;
            try {
              video.muted = savedMuted;
              if (Number.isFinite(savedVolume) && savedVolume > 0) {
                video.volume = savedVolume;
              }
              const desired = (window.__tubeliteSettings && window.__tubeliteSettings.defaultSpeed) || 1.0;
              if (Math.abs((video.playbackRate || 1.0) - desired) > 0.01) {
                video.playbackRate = desired;
              }
              if (video.paused && isDedicatedWatchPage() && !video.ended &&
                  location.href !== userPausedWatchKey && location.href !== window.__tlUserPausedWatchKey) {
                const p = video.play();
                if (p && typeof p.catch === 'function') p.catch(() => {});
              }
            } catch (_) {}
          }

          function tryClickSkipButtons(player, isAdShowing) {
            const scope = player || document;
            let clicked = false;
            for (const selector of SKIP_SELECTORS) {
              const btn = scope.querySelector(selector) || document.querySelector(selector);
              if (btn && isElementVisible(btn)) {
                if (triggerRobustClick(btn)) {
                  clicked = true;
                  reportAdSkippedOnce();
                }
              }
            }
            // Also match generic "Skip" buttons strictly inside the active player during an ad
            if (!clicked && isAdShowing && player) {
              const candidates = player.querySelectorAll('button');
              for (const btn of candidates) {
                const label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.textContent || '')).trim().toLowerCase();
                if ((label === 'skip' || label.includes('skip ad')) && isElementVisible(btn)) {
                  if (triggerRobustClick(btn)) {
                    clicked = true;
                    reportAdSkippedOnce();
                    break;
                  }
                }
              }
            }
            return clicked;
          }

          let playerCheckQueued = false;

          function attachPlayerObserver(player) {
            if (!player || player === observedPlayer) return;
            if (playerObserver) {
              playerObserver.disconnect();
            }
            observedPlayer = player;
            playerObserver = new MutationObserver(() => {
              // Observe player class changes (ad-showing / ad-interrupting) without thrashing JS.
              if (player.classList.contains('ad-showing') || player.classList.contains('ad-interrupting') || adWasShowing) {
                handleVideoAdsFast();
              }
            });
            playerObserver.observe(player, {
              attributes: true,
              attributeFilter: ['class']
            });
          }

          function handleVideoAdsFast() {
            const { player, video } = getActivePlayerAndVideo();
            if (player) attachPlayerObserver(player);
            if (typeof attachControlsObserver === 'function') {
              attachControlsObserver();
            }

            if (!window.__tubeliteAdBlockEnabled) {
              if (adWasShowing) {
                restoreAfterAd(video);
                reportPlaybackState();
              }
              return;
            }

            const isAdShowing = isActiveAdState(player);
            window.__tlIsAdShowing = isAdShowing;

            if (isAdShowing && video) {
              if (!adWasShowing) {
                savedMuted = video.muted;
                savedVolume = Number.isFinite(video.volume) ? video.volume : 1.0;
                adWasShowing = true;
                window.__tlIsAdShowing = true;
                lastSeekTarget = -1;
                lastSeekAt = 0;
                reportAdSkippedOnce();
              }

              // Immediately silence ad audio before seeking/skipping
              if (!video.muted) video.muted = true;

              // First try real skip buttons cleanly
              tryClickSkipButtons(player, true);

              // Smooth seek to just before the end (up to 600s) for instant ad finish
              const now = Date.now();
              const dur = video.duration;
              if (Number.isFinite(dur) && dur > 0.3 && dur <= 600 && video.readyState >= 1) {
                const target = Math.max(0, dur - 0.04);
                if (video.currentTime < target - 0.12 && (now - lastSeekAt > 120 || Math.abs(target - lastSeekTarget) > 0.5)) {
                  lastSeekAt = now;
                  lastSeekTarget = target;
                  try {
                    video.currentTime = target;
                  } catch (_) {
                    try { video.playbackRate = 16; } catch (__) {}
                  }
                } else if (video.playbackRate < 8) {
                  try { video.playbackRate = 16; } catch (_) {}
                }
              } else if (video.playbackRate < 8) {
                try { video.playbackRate = 16; } catch (_) {}
              }

              // Keep playback moving so ad ends immediately rather than sitting paused/muted
              if (video.paused && !video.ended) {
                try {
                  const p = video.play();
                  if (p && typeof p.catch === 'function') p.catch(() => {});
                } catch (_) {}
              }
            } else {
              // Fast-path during normal playback: only check lingering overlay close buttons
              const scope = player || document;
              const overlayClose = scope.querySelector('.ytp-ad-overlay-close-button');
              if (overlayClose && isElementVisible(overlayClose)) {
                if (triggerRobustClick(overlayClose)) {
                  reportAdSkippedOnce();
                }
              }
              if (adWasShowing) {
                restoreAfterAd(video);
                reportPlaybackState();
              }
            }
          }

          const NI_CARD_SELECTOR = 'ytm-rich-item-renderer, ytm-rich-grid-media, ytm-rich-grid-slim-media, ytm-video-with-context-renderer, ytm-compact-video-renderer, ytm-compact-autoplay-renderer, ytm-playlist-panel-video-renderer, yt-lockup-view-model, feed-item-view-model, ytm-video-card-renderer, ytm-grid-video-renderer, ytm-reel-item-renderer, ytm-shorts-lockup-view-model, shorts-lockup-view-model';
          const NI_STOP_WORDS = {
            the:1,and:1,for:1,with:1,from:1,this:1,that:1,your:1,you:1,are:1,was:1,were:1,
            have:1,has:1,had:1,not:1,but:1,what:1,when:1,where:1,how:1,why:1,who:1,all:1,
            new:1,best:1,top:1,full:1,video:1,videos:1,official:1,song:1,songs:1,status:1,
            shorts:1,short:1,live:1,part:1,episode:1,vlog:1,reel:1,reels:1,viral:1,
            trending:1,watch:1,subscribe:1,channel:1,hd:1,'4k':1,'1080p':1,'720p':1,
            '2023':1,'2024':1,'2025':1,'2026':1,'2027':1,hindi:1,english:1,urdu:1,
            tamil:1,telugu:1,reaction:1,review:1,explained:1,update:1,today:1,latest:1,
            super:1,mein:1,main:1,hai:1,hain:1,nahi:1,nhi:1,kya:1,kaise:1,karo:1,kare:1,
            karna:1,aur:1,par:1,liye:1,wala:1,wali:1,wale:1,bhi:1,toh:1,yeh:1,woh:1,jab:1,
            tab:1,sab:1,koi:1,kuch:1,dekho:1,dekhna:1,aaj:1,kal:1,abhi:1
          };

          function tokenizeTopicText(rawText) {
            if (!rawText) return [];
            const low = String(rawText).toLowerCase();
            let parts = null;
            try {
              parts = low.match(new RegExp('[\\p{L}\\p{N}]+', 'gu'));
            } catch (_) {
              parts = low.match(/[a-z0-9\u0900-\u097f]+/g);
            }
            if (!parts) return [];
            const seen = Object.create(null);
            const out = [];
            for (let i = 0; i < parts.length; i++) {
              const t = parts[i];
              if (t.length < 3) continue;
              if (/^\d+$/.test(t)) continue;
              if (NI_STOP_WORDS[t]) continue;
              if (!seen[t]) {
                seen[t] = true;
                out.push(t);
              }
            }
            return out;
          }

          function extractVideoIdFromUrlOrCard(rawUrl, cardEl) {
            if (rawUrl) {
              try {
                const u = new URL(rawUrl, location.origin);
                const v = u.searchParams.get('v');
                if (v && /^[A-Za-z0-9_-]{6,}$/.test(v)) return v;
                const m = (u.pathname || '').match(/\/(?:shorts|live|embed)\/([A-Za-z0-9_-]{6,})/);
                if (m && m[1]) return m[1];
              } catch (_) {}
            }
            if (cardEl && typeof cardEl.querySelector === 'function') {
              const img = cardEl.querySelector('img[src*="/vi/"], img[src*="/vi_webp/"]');
              const src = img ? (img.getAttribute('src') || '') : '';
              const tm = src.match(/\/vi(?:_webp)?\/([A-Za-z0-9_-]{6,})\//);
              if (tm && tm[1]) return tm[1];
            }
            return '';
          }

          function extractCardMetadata(card) {
            if (!card || typeof card.querySelector !== 'function') return null;
            const link = card.querySelector('a[href*="/watch?"], a[href*="/shorts/"], a[href*="/live/"]');
            const rawHref = link ? (link.getAttribute('href') || '') : '';
            const videoId = extractVideoIdFromUrlOrCard(rawHref, card);
            const url = rawHref
              ? (function() { try { return new URL(rawHref, location.origin).href; } catch (_) { return rawHref; } })()
              : (videoId ? ('https://m.youtube.com/watch?v=' + videoId) : '');

            let title = '';
            const titleEl = card.querySelector(
              'h3, h4, .media-item-headline, .compact-media-item-headline, #video-title, .yt-lockup-metadata-view-model__title, yt-formatted-string#video-title, .shortsLockupViewModelHostMetadataTitle span, .reel-item-endpoint .media-item-headline'
            );
            if (titleEl) {
              title = (titleEl.textContent || titleEl.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
            }
            if (!title && link) {
              const linkAria = (link.getAttribute('aria-label') || '').trim();
              const linkTxt = (link.textContent || '').replace(/\s+/g, ' ').trim();
              title = linkAria || (linkTxt.length > 8 && !/^\d+:\d+$/.test(linkTxt) ? linkTxt : '');
            }

            let channelName = '';
            let channelUrl = '';
            const chLink = card.querySelector('a[href^="/@"], a[href*="/@"], a[href*="/channel/"], a[href*="/c/"], a[href*="/user/"]');
            if (chLink) {
              const chHref = chLink.getAttribute('href') || '';
              try { channelUrl = new URL(chHref, location.origin).href; } catch (_) { channelUrl = chHref; }
              channelName = (chLink.textContent || chLink.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
            }
            if (!channelName) {
              const metaNodes = card.querySelectorAll(
                '.ytm-badge-and-byline-item-byline, ytm-badge-and-byline-renderer span, .compact-media-item-byline, .yt-content-metadata-view-model__metadata-text, ytm-channel-name, .subhead'
              );
              for (let i = 0; i < metaNodes.length; i++) {
                const candidate = (metaNodes[i].textContent || '').replace(/\s+/g, ' ').trim();
                if (!candidate || candidate === '•' || candidate.length < 2) continue;
                if (/^\d[\d.,kmb\s]*(views?|watching|ago|subscribers?)?$/i.test(candidate)) continue;
                if (/\b(views?|ago|watching)\b/i.test(candidate)) continue;
                channelName = candidate;
                break;
              }
            }

            return {
              card: card,
              videoId: videoId,
              url: url,
              title: title,
              channelName: channelName,
              channelUrl: channelUrl
            };
          }

          function normalizeChannelKeyJs(name, url) {
            if (url) {
              try {
                const p = (new URL(url, location.origin).pathname || '').replace(/\/+$/, '').toLowerCase();
                if (p.startsWith('/@') || p.startsWith('/channel/') || p.startsWith('/c/') || p.startsWith('/user/')) {
                  return p;
                }
              } catch (_) {}
            }
            const slug = (name || '').trim().toLowerCase().replace(/[^a-z0-9\u0900-\u097f]+/g, '_').replace(/^_+|_+$/g, '');
            return slug ? ('name:' + slug) : '';
          }

          function hideCardAndGridWrapper(card, vid) {
            if (!card) return;
            card.setAttribute('data-tl-not-interested', 'true');
            if (vid) card.setAttribute('data-tl-ni-vid', vid);
            card.style.setProperty('display', 'none', 'important');
            const richWrap = card.parentElement && card.parentElement.tagName === 'YTM-RICH-ITEM-RENDERER'
              ? card.parentElement
              : null;
            if (richWrap && richWrap !== card && richWrap.children.length <= 2) {
              richWrap.setAttribute('data-tl-not-interested', 'true');
              if (vid) richWrap.setAttribute('data-tl-ni-vid', vid);
              richWrap.style.setProperty('display', 'none', 'important');
            }
          }

          function applyNotInterestedFeedFilter() {
            const prof = window.__tubeliteNotInterestedProfile;
            if (!prof) return;
            const idsList = Array.isArray(prof.videoIds) ? prof.videoIds : [];
            const channelsMap = prof.channels || {};
            const topicsMap = prof.topics || {};
            if (idsList.length === 0 && Object.keys(channelsMap).length === 0 && Object.keys(topicsMap).length === 0) {
              return;
            }
            const ver = String(window.__tlNiProfileVersion || 1);
            const idSet = Object.create(null);
            for (let i = 0; i < idsList.length; i++) {
              idSet[idsList[i]] = true;
            }
            const path = (location.pathname || '').toLowerCase();
            const isSearchPage = path.startsWith('/results');
            let searchQueryTokens = Object.create(null);
            if (isSearchPage) {
              try {
                const sq = new URLSearchParams(location.search || '').get('search_query') || '';
                tokenizeTopicText(sq).forEach(t => { searchQueryTokens[t] = true; });
              } catch (_) {}
            }

            const cards = document.querySelectorAll(NI_CARD_SELECTOR);
            for (let i = 0; i < cards.length; i++) {
              const card = cards[i];
              const meta = extractCardMetadata(card);
              if (!meta || (!meta.videoId && !meta.title)) continue;

              const currentSig = ver + ':' + (meta.videoId || '') + ':' + (isSearchPage ? 'S' : 'F');
              const existingNi = card.getAttribute('data-tl-not-interested') === 'true';
              const existingVid = card.getAttribute('data-tl-ni-vid') || '';
              if (existingNi) {
                if (!meta.videoId || meta.videoId === existingVid || idSet[meta.videoId]) {
                  continue;
                }
                // Recycled DOM element now holds a different non-blocked video
                card.removeAttribute('data-tl-not-interested');
                card.removeAttribute('data-tl-ni-vid');
                card.style.removeProperty('display');
              }
              if (card.getAttribute('data-tl-ni-sig') === currentSig) continue;
              card.setAttribute('data-tl-ni-sig', currentSig);

              let hideReason = '';
              if (!isSearchPage && meta.videoId && idSet[meta.videoId]) {
                hideReason = 'exact';
              } else {
                const chKey = normalizeChannelKeyJs(meta.channelName, meta.channelUrl);
                const chNameFallback = meta.channelName ? ('name:' + meta.channelName.trim().toLowerCase().replace(/[^a-z0-9\u0900-\u097f]+/g, '_').replace(/^_+|_+$/g, '')) : '';
                const chWeight = (chKey && channelsMap[chKey]) || (chNameFallback && channelsMap[chNameFallback]) || 0;

                const titleTokens = tokenizeTopicText(meta.title);
                let matchedCount = 0;
                let matchedScore = 0;
                for (let j = 0; j < titleTokens.length; j++) {
                  const tok = titleTokens[j];
                  if (isSearchPage && searchQueryTokens[tok]) continue;
                  const w = topicsMap[tok] || 0;
                  if (w > 0) {
                    matchedCount++;
                    matchedScore += w;
                  }
                }

                if (isSearchPage) {
                  if (chWeight >= 2 || (matchedCount >= 3 && matchedScore >= 3)) {
                    hideReason = 'similar_search';
                  }
                } else {
                  if ((matchedCount >= 2 && matchedScore >= 2) ||
                      (chWeight >= 1 && matchedCount >= 1) ||
                      chWeight >= 2) {
                    hideReason = 'similar_feed';
                  }
                }
              }

              if (hideReason) {
                hideCardAndGridWrapper(card, meta.videoId);
              }
            }
          }
          window.__tubeliteApplyNotInterestedFilter = applyNotInterestedFeedFilter;

          function scanFeedAds() {
            const adBlockOn = !!window.__tubeliteAdBlockEnabled;
            const hideShortsOn = !!(window.__tubeliteSettings && window.__tubeliteSettings.hideShorts);

            applyNotInterestedFeedFilter();
            if (!adBlockOn && !hideShortsOn) return;

            if (adBlockOn) {
              const cards = document.querySelectorAll(
                'ytm-rich-item-renderer:not([data-tl-checked]), ytm-video-with-context-renderer:not([data-tl-checked]), ytm-compact-video-renderer:not([data-tl-checked]), ytm-item-section-renderer:not([data-tl-checked]), ytm-reel-video-renderer:not([data-tl-checked])'
              );
              cards.forEach(card => {
                card.setAttribute('data-tl-checked', '1');
                const isSection = card.tagName === 'YTM-ITEM-SECTION-RENDERER';
                if (isSection && card.querySelector('#movie_player, ytm-slim-video-metadata-section-renderer, ytm-single-column-watch-next-results-renderer')) {
                  return;
                }
                const directAd = card.querySelector(
                  'ytm-ad-slot-renderer, ad-slot-renderer, ytm-promoted-video-renderer, ytm-promoted-sparkles-web-renderer, ytm-in-feed-ad-layout-renderer, ytm-ad-badge-renderer, .badge-style-type-ad, [aria-label="Sponsored"], [aria-label="Ad"]'
                );
                if (directAd && (!isSection || card.children.length <= 2)) {
                  card.style.display = 'none';
                  reportAdSkippedOnce();
                  return;
                }
                if (isSection) return;
                const badges = card.querySelectorAll('ytm-badge-supported-renderer span, .badge-shape-wiz__text, .ytm-badge-supported-renderer span');
                for (let i = 0; i < badges.length; i++) {
                  const label = (badges[i].textContent || '').trim().toLowerCase();
                  if (label === 'sponsored' || label === 'ad' || label === 'प्रायोजित') {
                    card.style.display = 'none';
                    reportAdSkippedOnce();
                    return;
                  }
                }
              });
            }

            if (hideShortsOn) {
              // 1. Mark individual video/search cards containing Shorts links or Shorts overlays
              const shortCards = document.querySelectorAll(
                'ytm-video-with-context-renderer:not([data-tl-shorts-checked]), ytm-compact-video-renderer:not([data-tl-shorts-checked]), ytm-rich-item-renderer:not([data-tl-shorts-checked]), ytm-video-card-renderer:not([data-tl-shorts-checked]), yt-lockup-view-model:not([data-tl-shorts-checked]), ytm-reel-item-renderer:not([data-tl-shorts-checked]), ytm-shorts-lockup-view-model:not([data-tl-shorts-checked]), shorts-lockup-view-model:not([data-tl-shorts-checked])'
              );
              shortCards.forEach(card => {
                card.setAttribute('data-tl-shorts-checked', '1');
                if (card.tagName === 'YTM-REEL-ITEM-RENDERER' ||
                    card.tagName === 'YTM-SHORTS-LOCKUP-VIEW-MODEL' ||
                    card.tagName === 'SHORTS-LOCKUP-VIEW-MODEL' ||
                    card.querySelector('a[href*="/shorts/"], ytm-shorts-lockup-view-model, shorts-lockup-view-model, [overlay-style="SHORTS"]')) {
                  card.setAttribute('data-tl-short-item', 'true');
                }
              });

              // 2. Mark Shorts shelves & search Shorts sections without hiding regular search videos
              const shelves = document.querySelectorAll(
                'ytm-reel-shelf-renderer:not([data-tl-shorts-checked]), reel-shelf-view-model:not([data-tl-shorts-checked]), grid-shelf-view-model:not([data-tl-shorts-checked]), ytm-shelf-renderer:not([data-tl-shorts-checked]), ytm-rich-section-renderer:not([data-tl-shorts-checked])'
              );
              shelves.forEach(sec => {
                sec.setAttribute('data-tl-shorts-checked', '1');
                const tag = sec.tagName;
                if (tag === 'YTM-REEL-SHELF-RENDERER' ||
                    tag === 'REEL-SHELF-VIEW-MODEL' ||
                    sec.querySelector('ytm-reel-shelf-renderer, reel-shelf-view-model, ytm-shorts-lockup-view-model, shorts-lockup-view-model, ytm-reel-item-renderer, a[href*="/shorts/"]')) {
                  sec.setAttribute('data-tl-short-item', 'true');
                } else {
                  const titleEl = sec.querySelector('h2, .shelf-title, .yt-shelf-header-layout__title, span');
                  const titleTxt = titleEl ? (titleEl.textContent || '').trim().toLowerCase() : '';
                  if (titleTxt === 'shorts') {
                    sec.setAttribute('data-tl-short-item', 'true');
                  }
                }
              });

              // 3. Collapse Shorts-only search item-section containers so no empty gap remains
              const searchSections = document.querySelectorAll('ytm-item-section-renderer:not([data-tl-shorts-checked])');
              searchSections.forEach(sec => {
                sec.setAttribute('data-tl-shorts-checked', '1');
                const hasShorts = !!sec.querySelector('ytm-reel-shelf-renderer, reel-shelf-view-model, ytm-shorts-lockup-view-model, shorts-lockup-view-model, a[href*="/shorts/"]');
                if (!hasShorts) return;
                const hasRegularVideo = !!sec.querySelector('a[href*="/watch?"], a[href*="/channel/"], a[href^="/@"], ytm-channel-renderer');
                if (!hasRegularVideo) {
                  sec.setAttribute('data-tl-short-item', 'true');
                }
              });

              // 4. Hide Shorts filter chips / tabs on Search, Home, and Channel pages
              const chips = document.querySelectorAll(
                'ytm-chip-cloud-chip-renderer:not([data-tl-shorts-checked]), yt-chip-cloud-chip-renderer:not([data-tl-shorts-checked]), chip-view-model:not([data-tl-shorts-checked]), yt-tab-shape:not([data-tl-shorts-checked]), [role="tab"]:not([data-tl-shorts-checked])'
              );
              chips.forEach(chip => {
                chip.setAttribute('data-tl-shorts-checked', '1');
                const txt = (chip.textContent || '').replace(/\s+/g, ' ').trim().toLowerCase();
                if (txt === 'shorts') {
                  chip.setAttribute('data-tl-short-item', 'true');
                }
              });
            }
          }

          function dismissSignInPrompts() {
            for (const selector of DISMISS_POPUP_SELECTORS) {
              const btn = document.querySelector(selector);
              if (btn) {
                try { btn.click(); } catch (_) {}
              }
            }
            const dialogs = document.querySelectorAll('tp-yt-paper-dialog[opened], ytm-dialog-renderer, .dialog-container');
            dialogs.forEach(dlg => {
              if (dlg.dataset && dlg.dataset.tlIgnored === '1') return;
              const txt = (dlg.textContent || '').toLowerCase();
              if (txt.includes('sign in to confirm') ||
                  txt.includes('sign in to youtube') ||
                  txt.includes('open in the youtube app') ||
                  txt.includes('ad blockers are not allowed') ||
                  (Date.now() < lastNotInterestedSuppressSignInUntil && txt.includes('sign in'))) {
                const closeBtn = dlg.querySelector('button[aria-label*="Close"], button[aria-label*="Dismiss"], button[aria-label*="Cancel"], .dialog-header button');
                if (closeBtn) {
                  try { closeBtn.click(); } catch (_) {}
                } else {
                  dlg.style.display = 'none';
                  dlg.removeAttribute('opened');
                }
              } else if (txt.length > 20) {
                if (dlg.dataset) dlg.dataset.tlIgnored = '1';
              }
            });
          }

          function isDedicatedWatchPage() {
            const p = location.pathname || '';
            const href = location.href || '';
            return p.startsWith('/watch') ||
              p.startsWith('/shorts') ||
              p.startsWith('/live') ||
              p.startsWith('/embed') ||
              href.includes('watch?v=');
          }

          let lastOverflowTapAt = 0;
          let lastOverflowCardContext = null;
          let lastNotInterestedSuppressSignInUntil = 0;

          function getWatchVideoMeta() {
            const titleEl = document.querySelector(
              'h2.slim-video-information-title, .slim-video-metadata-header h2, h1.ytm-video-metadata-title, ytm-video-description-header-renderer .title, meta[property="og:title"]'
            );
            const channelEl = document.querySelector(
              '.slim-owner-channel-name, ytm-slim-owner-renderer .subhead, .ytm-channel-name, ytm-slim-owner-renderer a'
            );
            let title = '';
            if (titleEl) {
              title = titleEl.tagName === 'META' ? (titleEl.getAttribute('content') || '') : (titleEl.textContent || '');
            }
            if (!title) {
              title = (document.title || '').replace(/\s*-\s*YouTube\s*$/i, '').trim();
            }
            const channel = channelEl ? (channelEl.textContent || '').trim() : '';
            return { title: title.trim(), channel: channel };
          }

          const SHADOW_HOST_HINT = 'yt-icon, yt-animated-icon, yt-spec-button-shape-next, ytm-feed-nudge-renderer, feed-nudge-view-model, ytm-empty-state-renderer, ytm-search-nudge-renderer, yt-player-controls-overlay, bottom-sheet-container, ytm-bottom-sheet-renderer, ytm-bottom-sheet-list-renderer, yt-sheet-view-model, yt-bottom-sheet-view-model, yt-contextual-sheet-layout, ytm-popup-container, ytm-menu-popup-renderer, ytm-dialog, ytm-dialog-container, yt-dialog-view-model, tp-yt-paper-dialog, tp-yt-iron-dropdown, c3-overlay, #movie_player, ytm-watch';

          function queryAllDeep(rootNode, selector, fullScan) {
            const results = [];
            try {
              const direct = rootNode.querySelectorAll(selector);
              for (let i = 0; i < direct.length; i++) results.push(direct[i]);
            } catch (_) {}
            try {
              const hosts = rootNode.querySelectorAll(SHADOW_HOST_HINT);
              for (let i = 0; i < hosts.length; i++) {
                const sr = hosts[i].shadowRoot;
                if (sr) {
                  const nested = queryAllDeep(sr, selector, false);
                  for (let j = 0; j < nested.length; j++) results.push(nested[j]);
                }
              }
            } catch (_) {}
            return results;
          }

          function isMenuElementVisible(el) {
            if (!el || el.nodeType !== 1) return false;
            try {
              const style = window.getComputedStyle(el);
              if (!style) return false;
              if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') {
                return false;
              }
              if (style.display === 'contents') return false;
              const rect = el.getBoundingClientRect();
              return rect.width >= 100 && rect.height >= 28;
            } catch (_) {
              return false;
            }
          }

          function isVerticalContainer(parent) {
            if (!parent || parent.nodeType !== 1) return false;
            try {
              const style = window.getComputedStyle(parent);
              if (!style) return true;
              if (style.display === 'flex' || style.display === 'inline-flex') {
                return style.flexDirection !== 'row' && style.flexDirection !== 'row-reverse';
              }
              if (style.display === 'grid' && style.gridAutoFlow && style.gridAutoFlow.includes('column')) {
                return false;
              }
              return true;
            } catch (_) {
              return true;
            }
          }

          function getCleanButtonText(el) {
            if (!el) return '';
            const raw = (el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
            return raw.toLowerCase();
          }

          function hasVisibleOverflowMenuText(txt) {
            if (!txt) return false;
            const tokens = [
              'share', 'save', 'report', 'captions', 'subtitles', 'playback speed',
              'quality', 'loop video', 'loop', 'help', 'feedback', 'listen with',
              'ambient mode', 'stable volume', 'sleep timer', 'audio track',
              'more info', 'copy link', 'add to', 'not interested', 'playlist',
              'play next', 'watch later', 'send feedback', 'transcribe', 'remix',
              'don\'t recommend', 'hide', 'block', 'clip', 'download',
              'शेयर', 'सेव', 'रिपोर्ट', 'कैप्शन', 'गुणवत्ता', 'प्लेबैक गति', 'डाउनलोड'
            ];
            for (let i = 0; i < tokens.length; i++) {
              if (txt.includes(tokens[i])) return true;
            }
            return false;
          }

          function isExactDownloadAction(label) {
            if (!label || label.length > 36) return false;
            if (label.includes('youtube app') || label.includes('get the app') || label.includes('open app')) return false;
            return label === 'download' ||
              label === 'download video' ||
              label === 'downloads' ||
              label === 'डाउनलोड' ||
              label.startsWith('download ') ||
              label.includes('download video');
          }

          function isExactSaveAction(label) {
            if (!label || label.length > 42) return false;
            if (label.includes('save changes') || label.includes('save settings') || label.includes('data saver')) return false;
            return label === 'save' ||
              label === 'saved' ||
              label === 'save video' ||
              label === 'save to playlist' ||
              label === 'save to watch later' ||
              label === 'watch later' ||
              label === 'bookmark' ||
              label === 'सेव' ||
              label.startsWith('save to ');
          }

          function closeOpenBottomSheet() {
            try {
              const backdrops = queryAllDeep(
                document,
                'tp-yt-iron-overlay-backdrop, .cbox, .bottom-sheet-overlay, .scrim, .dialog-backdrop, .bottom-sheet-container-background'
              );
              backdrops.forEach(b => { try { b.click(); } catch (_) {} });
              const closeBtns = queryAllDeep(
                document,
                'bottom-sheet-container button[aria-label*="Close" i], ytm-bottom-sheet-renderer button[aria-label*="Close" i], yt-sheet-view-model button[aria-label*="Close" i], [role="dialog"] button[aria-label*="Close" i]'
              );
              closeBtns.forEach(b => { try { b.click(); } catch (_) {} });
              document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', keyCode: 27, bubbles: true }));
            } catch (_) {}
          }

          function findVisibleMenuAppendParent() {
            const recentlyTapped = (Date.now() - lastOverflowTapAt) < 4800;
            const menuRowSelector = 'ytm-menu-service-item-renderer, ytm-menu-navigation-item-renderer, ytm-menu-item, yt-list-item-view-model, ytm-list-item-view-model, button.menu-item-button, [role="menuitem"], [role="option"]';

            // Strategy 1: Known sheet / dialog / popup containers (fast light-DOM query first, shadow fallback only if needed)
            const containerSelector = [
              '.bottom-sheet-layout-content-wrapper',
              '.yt-spec-bottom-sheet-layout',
              '.ytm-bottom-sheet-layout',
              '.ytm-bottom-sheet-container',
              '.bottom-sheet-container',
              'bottom-sheet-container',
              'ytm-bottom-sheet-renderer',
              'ytm-bottom-sheet-list-renderer',
              'yt-bottom-sheet-layout',
              'ytm-menu-popup-renderer',
              'yt-sheet-view-model',
              'yt-bottom-sheet-view-model',
              'tp-yt-paper-dialog[opened]',
              '[role="menu"]',
              '[role="dialog"]',
              '.menu-content',
              '.bottom-sheet-media-menu'
            ].join(',');
            let candidates = Array.from(document.querySelectorAll(containerSelector));
            if (candidates.length === 0) {
              candidates = queryAllDeep(document, containerSelector);
            }
            for (let i = candidates.length - 1; i >= 0; i--) {
              const el = candidates[i];
              if (!isMenuElementVisible(el)) continue;
              // Never inject directly into an inline action strip or player chrome
              if (el.closest && el.closest('ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ytm-mobile-topbar-renderer')) {
                continue;
              }
              const txt = (el.textContent || '').toLowerCase();
              const rows = el.querySelectorAll(menuRowSelector + ', button');
              const isVideoMenu = hasVisibleOverflowMenuText(txt);
              const isFreshSheet = recentlyTapped && rows.length >= 1;
              if (!isVideoMenu && !isFreshSheet) continue;
              if (txt.includes('comments') && txt.includes('top') && !txt.includes('save') && !txt.includes('quality') && !txt.includes('playback speed')) {
                continue;
              }
              if (txt.includes('sign in to') && !txt.includes('save') && !txt.includes('share') && !txt.includes('quality')) {
                continue;
              }
              const firstRow = el.querySelector(menuRowSelector);
              if (firstRow && firstRow.parentElement && isVerticalContainer(firstRow.parentElement)) {
                const p = firstRow.parentElement;
                if (p.children.length >= 2 || p === el) return { parent: p, root: el };
                if (p.parentElement && el.contains(p.parentElement) && isVerticalContainer(p.parentElement)) {
                  return { parent: p.parentElement, root: el };
                }
                return { parent: p, root: el };
              }
              const listBox = el.querySelector('tp-yt-paper-listbox, yt-list-view-model, ytm-bottom-sheet-list-renderer, .menu-content, .bottom-sheet-media-menu, .bottom-sheet-layout-content-wrapper');
              if (listBox && isVerticalContainer(listBox)) {
                return { parent: listBox, root: el };
              }
              if (isVerticalContainer(el)) {
                return { parent: el, root: el };
              }
            }

            // Strategy 2: Direct vertical menu row anchor fallback (immune to YouTube renaming sheet tags)
            const menuWords = [
              'share', 'save', 'save to playlist', 'report', 'captions', 'subtitles',
              'quality', 'playback speed', 'loop video', 'loop', 'help & feedback', 'help',
              'send feedback', 'listen with', 'audio track', 'stable volume', 'sleep timer',
              'ambient mode', 'copy link', 'add to queue', 'not interested', 'play next',
              'watch later', 'शेयर', 'सेव', 'रिपोर्ट', 'कैप्शन', 'गुणवत्ता'
            ];
            const buttons = queryAllDeep(document, 'button, [role="menuitem"], [role="option"], ytm-menu-item, ytm-menu-service-item-renderer, ytm-menu-navigation-item-renderer, yt-list-item-view-model');
            for (let i = buttons.length - 1; i >= 0; i--) {
              const b = buttons[i];
              if (b.id === 'tubelite-menu-download-item') continue;
              if (!isMenuElementVisible(b)) continue;
              // Must NOT be in the inline watch metadata action strip or player top bar
              if (b.closest('ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ytm-mobile-topbar-renderer, #movie_player')) {
                continue;
              }
              const txt = getCleanButtonText(b);
              if (!txt || txt.length > 34) continue;
              let matched = false;
              for (let w = 0; w < menuWords.length; w++) {
                if (txt === menuWords[w] || txt.startsWith(menuWords[w] + ' ')) {
                  matched = true;
                  break;
                }
              }
              if (!matched) continue;
              const rect = b.getBoundingClientRect();
              if (rect.width < 120) continue;
              // Climb up to the vertical list container holding >= 2 items
              let curr = b.parentElement;
              for (let depth = 0; depth < 4 && curr && curr !== document.body; depth++) {
                if (isVerticalContainer(curr) && curr.children.length >= 2) {
                  return { parent: curr, root: curr };
                }
                curr = curr.parentElement;
              }
            }

            // Strategy 3: Any freshly opened fixed bottom sheet right after tapping a 3-dot icon
            if (recentlyTapped) {
              const allDivs = document.querySelectorAll('div, section, aside');
              for (let i = allDivs.length - 1; i >= 0; i--) {
                const el = allDivs[i];
                if (!el || el.children.length < 1) continue;
                try {
                  const style = window.getComputedStyle(el);
                  if (style.position !== 'fixed') continue;
                  const rect = el.getBoundingClientRect();
                  if (rect.bottom < window.innerHeight - 60) continue;
                  if (rect.width < window.innerWidth * 0.55) continue;
                  if (rect.height < 64 || rect.height > window.innerHeight * 0.94) continue;
                  if (el.querySelector('video, input[type="search"]')) continue;
                  const row = el.querySelector('button, [role="menuitem"], [role="option"]');
                  if (row && row.parentElement && isVerticalContainer(row.parentElement)) {
                    return { parent: row.parentElement, root: el };
                  }
                } catch (_) {}
              }
            }
            return null;
          }

          function resolveMenuTextColor(container, sibling) {
            try {
              const probe = sibling || container;
              const color = window.getComputedStyle(probe).color;
              if (color && color !== 'rgba(0, 0, 0, 0)' && color !== 'transparent') {
                return color;
              }
            } catch (_) {}
            const isDark = document.documentElement.getAttribute('dark') !== null ||
              (window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches);
            return isDark ? '#F1F1F1' : '#0F0F0F';
          }

          function hasNativeDownloadRow(rootEl) {
            if (!rootEl) return false;
            const items = rootEl.querySelectorAll('button, [role="menuitem"], [role="option"], ytm-menu-item, ytm-menu-service-item-renderer, ytm-menu-navigation-item-renderer, yt-list-item-view-model');
            for (let i = 0; i < items.length; i++) {
              const el = items[i];
              if (el.id === 'tubelite-menu-download-item' || el.id === 'tubelite-menu-not-interested-item') continue;
              const txt = getCleanButtonText(el);
              if (txt === 'download' || txt === 'download video' || txt === 'डाउनलोड') {
                if (isMenuElementVisible(el)) {
                  return true;
                }
              }
            }
            return false;
          }

          function isExactNotInterestedAction(label) {
            if (!label || label.length > 48) return false;
            return label === 'not interested' ||
              label === 'not interested in this video' ||
              label === 'नॉट इंटरेस्टेड' ||
              label === 'रुचि नहीं है' ||
              label.startsWith('not interested ');
          }

          function hasNativeNotInterestedRow(rootEl) {
            if (!rootEl) return false;
            const items = rootEl.querySelectorAll('button, [role="menuitem"], [role="option"], ytm-menu-item, ytm-menu-service-item-renderer, ytm-menu-navigation-item-renderer, yt-list-item-view-model');
            for (let i = 0; i < items.length; i++) {
              const el = items[i];
              if (el.id === 'tubelite-menu-not-interested-item' || el.id === 'tubelite-menu-download-item') continue;
              const txt = getCleanButtonText(el);
              if (isExactNotInterestedAction(txt)) {
                if (isMenuElementVisible(el)) {
                  return true;
                }
              }
            }
            return false;
          }

          function isVideoSettingsSheet(rootEl) {
            if (!rootEl) return false;
            const txt = (rootEl.textContent || '').toLowerCase();
            const hasSettingsTokens = txt.includes('playback speed') ||
              txt.includes('quality') ||
              txt.includes('sleep timer') ||
              txt.includes('stable volume') ||
              txt.includes('captions');
            const hasCardTokens = txt.includes('save to watch later') ||
              txt.includes('save to playlist') ||
              txt.includes('add to queue') ||
              txt.includes('share') ||
              txt.includes('report');
            return hasSettingsTokens && !hasCardTokens;
          }

          function createDownloadIconSvg() {
            const SVG_NS = 'http://www.w3.org/2000/svg';
            const svg = document.createElementNS(SVG_NS, 'svg');
            svg.setAttribute('viewBox', '0 0 24 24');
            svg.setAttribute('width', '24');
            svg.setAttribute('height', '24');
            svg.setAttribute('fill', 'currentColor');
            svg.setAttribute('aria-hidden', 'true');
            svg.style.flexShrink = '0';
            svg.style.display = 'block';
            const path = document.createElementNS(SVG_NS, 'path');
            path.setAttribute('d', 'M5 20h14v-2H5v2zm14-9h-4V3H9v6H5l7 7 7-7z');
            svg.appendChild(path);
            return svg;
          }

          function createNotInterestedIconSvg() {
            const SVG_NS = 'http://www.w3.org/2000/svg';
            const svg = document.createElementNS(SVG_NS, 'svg');
            svg.setAttribute('viewBox', '0 0 24 24');
            svg.setAttribute('width', '24');
            svg.setAttribute('height', '24');
            svg.setAttribute('fill', 'currentColor');
            svg.setAttribute('aria-hidden', 'true');
            svg.style.flexShrink = '0';
            svg.style.display = 'block';
            const path = document.createElementNS(SVG_NS, 'path');
            path.setAttribute('d', 'M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2zm0 18c-4.42 0-8-3.58-8-8 0-1.85.63-3.55 1.69-4.9L16.9 18.31C15.55 19.37 13.85 20 12 20zm6.31-3.1L7.1 5.69C8.45 4.63 10.15 4 12 4c4.42 0 8 3.58 8 8 0 1.85-.63 3.55-1.69 4.9z');
            svg.appendChild(path);
            return svg;
          }

          function createStyledSheetMenuButton(id, ariaLabel, labelText, iconSvg, textColor) {
            // Trusted-Types-safe DOM creation (never assign innerHTML on m.youtube.com!).
            const btn = document.createElement('button');
            btn.id = id;
            btn.type = 'button';
            btn.setAttribute('role', 'menuitem');
            btn.setAttribute('aria-label', ariaLabel);
            btn.style.setProperty('display', 'flex', 'important');
            btn.style.setProperty('flex-direction', 'row', 'important');
            btn.style.setProperty('align-items', 'center', 'important');
            btn.style.setProperty('gap', '16px', 'important');
            btn.style.setProperty('width', '100%', 'important');
            btn.style.setProperty('min-height', '48px', 'important');
            btn.style.setProperty('padding', '12px 16px', 'important');
            btn.style.setProperty('margin', '0', 'important');
            btn.style.setProperty('border', 'none', 'important');
            btn.style.setProperty('background', 'transparent', 'important');
            btn.style.setProperty('color', textColor, 'important');
            btn.style.setProperty('font-size', '16px', 'important');
            btn.style.setProperty('font-weight', '400', 'important');
            btn.style.setProperty('line-height', '22px', 'important');
            btn.style.setProperty('text-align', 'left', 'important');
            btn.style.setProperty('cursor', 'pointer', 'important');
            btn.style.setProperty('box-sizing', 'border-box', 'important');
            btn.style.setProperty('font-family', 'Roboto,Arial,sans-serif', 'important');
            btn.style.setProperty('position', 'relative', 'important');
            btn.style.setProperty('flex-shrink', '0', 'important');
            btn.style.setProperty('z-index', '2147483647', 'important');
            btn.style.setProperty('visibility', 'visible', 'important');
            btn.style.setProperty('opacity', '1', 'important');
            btn.style.setProperty('pointer-events', 'auto', 'important');

            btn.appendChild(iconSvg);
            const label = document.createElement('span');
            label.textContent = labelText;
            label.style.setProperty('flex', '1', 'important');
            label.style.setProperty('color', 'inherit', 'important');
            label.style.setProperty('pointer-events', 'none', 'important');
            btn.appendChild(label);
            return btn;
          }

          function handleNotInterestedSelection(ctx) {
            if (!ctx) return;
            lastNotInterestedSuppressSignInUntil = Date.now() + 2600;
            try {
              if (ctx.card && ctx.card.isConnected) {
                hideCardAndGridWrapper(ctx.card, ctx.videoId);
              }
              const prof = window.__tubeliteNotInterestedProfile || { videoIds: [], channels: {}, topics: {} };
              if (!Array.isArray(prof.videoIds)) prof.videoIds = [];
              if (!prof.channels) prof.channels = {};
              if (!prof.topics) prof.topics = {};
              if (ctx.videoId && prof.videoIds.indexOf(ctx.videoId) === -1) {
                prof.videoIds.unshift(ctx.videoId);
              }
              const chKey = normalizeChannelKeyJs(ctx.channelName, ctx.channelUrl);
              if (chKey) {
                prof.channels[chKey] = (prof.channels[chKey] || 0) + 1;
              }
              tokenizeTopicText(ctx.title).slice(0, 10).forEach(tok => {
                prof.topics[tok] = (prof.topics[tok] || 0) + 1;
              });
              window.__tubeliteNotInterestedProfile = prof;
              window.__tlNiProfileVersion = (window.__tlNiProfileVersion || 0) + 1;
              try { window.localStorage.setItem('__tl_ni_profile', JSON.stringify(prof)); } catch (_) {}
            } catch (_) {}

            const targetUrl = ctx.url || (ctx.videoId ? ('https://m.youtube.com/watch?v=' + ctx.videoId) : '');
            if (targetUrl && window.TubeLiteBridge && typeof window.TubeLiteBridge.requestNotInterested === 'function') {
              window.TubeLiteBridge.requestNotInterested(
                targetUrl,
                ctx.title || '',
                ctx.channelName || '',
                ctx.channelUrl || ''
              );
            }
          }

          let activeInjectedMenuBtn = null;
          let activeInjectedMenuRoot = null;

          function clearInjectedMenuBtn() {
            if (activeInjectedMenuBtn) {
              try { activeInjectedMenuBtn.remove(); } catch (_) {}
            }
            activeInjectedMenuBtn = null;
            activeInjectedMenuRoot = null;
          }

          function injectDownloadMenuItem() {
            try {
              const hasFreshCardCtx = !!(
                lastOverflowCardContext &&
                (Date.now() - lastOverflowCardContext.capturedAt) < 8000 &&
                lastOverflowCardContext.card
              );
              const onDedicatedWatch = isDedicatedWatchPage();
              if (!onDedicatedWatch && !hasFreshCardCtx) {
                clearInjectedMenuBtn();
                return;
              }

              // Fast path when menu button is already live inside an open sheet: zero DOM scans.
              if (activeInjectedMenuBtn && activeInjectedMenuBtn.isConnected) {
                if (!activeInjectedMenuRoot || !isMenuElementVisible(activeInjectedMenuRoot)) {
                  clearInjectedMenuBtn();
                } else {
                  return;
                }
              } else {
                activeInjectedMenuBtn = null;
                activeInjectedMenuRoot = null;
              }

              const recentlyTapped = (Date.now() - lastOverflowTapAt) < 4800;
              // Never match persistent shell nodes (ytm-popup-container, c3-overlay, tp-yt-iron-dropdown).
              const hasOpenSheet = !!document.querySelector(
                'bottom-sheet-container:not(:empty), ytm-bottom-sheet-renderer, ytm-bottom-sheet-list-renderer, yt-bottom-sheet-layout, yt-sheet-view-model, yt-bottom-sheet-view-model, tp-yt-paper-dialog[opened], [role="menu"]'
              );
              if (!recentlyTapped && !hasOpenSheet) {
                return;
              }

              const found = findVisibleMenuAppendParent();
              if (!found || !found.parent) return;

              const appendParent = found.parent;
              const sampleSibling = appendParent.querySelector('button, ytm-menu-item, [role="menuitem"], [role="option"], yt-list-item-view-model');
              const textColor = resolveMenuTextColor(appendParent, sampleSibling);

              // Mode 1: Home / Search / Channel / Up Next video card 3-dots -> inject "Not interested"
              if (hasFreshCardCtx) {
                if (isVideoSettingsSheet(found.root)) return;
                if (hasNativeNotInterestedRow(found.root)) return;
                if (found.root.querySelector('#tubelite-menu-not-interested-item')) return;

                const capturedCtx = lastOverflowCardContext;
                const btn = createStyledSheetMenuButton(
                  'tubelite-menu-not-interested-item',
                  'Not interested',
                  'Not interested',
                  createNotInterestedIconSvg(),
                  textColor
                );
                btn.addEventListener('click', (e) => {
                  e.preventDefault();
                  e.stopPropagation();
                  e.stopImmediatePropagation();
                  closeOpenBottomSheet();
                  clearInjectedMenuBtn();
                  handleNotInterestedSelection(capturedCtx);
                });

                if (appendParent.firstChild && appendParent.children.length >= 1) {
                  const targetRef = appendParent.children.length >= 2 ? appendParent.children[1] : appendParent.firstChild;
                  appendParent.insertBefore(btn, targetRef);
                } else {
                  appendParent.appendChild(btn);
                }
                activeInjectedMenuBtn = btn;
                activeInjectedMenuRoot = found.root;
                return;
              }

              // Mode 2: Watch page video action / settings overflow -> inject "Download"
              if (!onDedicatedWatch) return;
              if (hasNativeDownloadRow(found.root)) return;
              if (found.root.querySelector('#tubelite-menu-download-item')) return;

              const btn = createStyledSheetMenuButton(
                'tubelite-menu-download-item',
                'Download',
                'Download',
                createDownloadIconSvg(),
                textColor
              );
              btn.addEventListener('click', (e) => {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                const meta = getWatchVideoMeta();
                closeOpenBottomSheet();
                if (window.TubeLiteBridge && typeof window.TubeLiteBridge.requestDownload === 'function') {
                  window.TubeLiteBridge.requestDownload(location.href, meta.title, meta.channel);
                }
              });

              if (appendParent.firstChild && appendParent.children.length >= 1) {
                const targetRef = appendParent.children.length >= 2 ? appendParent.children[1] : appendParent.firstChild;
                appendParent.insertBefore(btn, targetRef);
              } else {
                appendParent.appendChild(btn);
              }
              activeInjectedMenuBtn = btn;
              activeInjectedMenuRoot = found.root;
            } catch (_) {}
          }

          function isInlineFeedPreviewVideo(v) {
            if (!v || typeof v.closest !== 'function') return false;
            if (window.__tlIsWatchContainer || isDedicatedWatchPage()) {
              return false;
            }
            // On Home, Search, Subscriptions, and Channel feeds, m.youtube.com mounts inline preview
            // <video> elements inside .html5-video-player / #movie_player inside preview containers.
            return true;
          }

          window.__tubeliteEnforceFeedPlayback = function() {
            const cfg = window.__tubeliteSettings;
            if (window.__tlIsWatchContainer || isDedicatedWatchPage()) return;
            const feedDisabled = !!(cfg && !cfg.playbackInFeeds);
            const shouldPauseFeed = !!(window.__tubeliteMiniActive || feedDisabled);
            if (!shouldPauseFeed) return;
            const videos = document.querySelectorAll('video');
            videos.forEach(v => {
              if (!isInlineFeedPreviewVideo(v)) return;
              try {
                v.autoplay = false;
                if (!v.paused) {
                  if (typeof window.__tlOrigMediaPause === 'function') {
                    window.__tlOrigMediaPause.call(v);
                  } else {
                    v.pause();
                  }
                }
                if (feedDisabled && v.readyState >= 1 && v.currentTime > 0) {
                  v.currentTime = 0;
                }
              } catch (_) {}
            });
            if (feedDisabled) {
              try {
                document.querySelectorAll('#inline-preview-player, ytm-video-preview-renderer #movie_player').forEach(p => {
                  if (typeof p.pauseVideo === 'function') p.pauseVideo();
                });
              } catch (_) {}
            }
          };

          window.__tubeliteApplyPlayerSettings = function(force) {
            const cfg = window.__tubeliteSettings;
            if (!cfg) return;
            if (!cfg.playbackInFeeds && !isDedicatedWatchPage()) {
              window.__tubeliteEnforceFeedPlayback();
              return;
            }
            const { video } = getActivePlayerAndVideo();
            if (!video) return;

            if (!adWasShowing) {
              const srcKey = video.currentSrc || location.href;
              if (force || srcKey !== lastAppliedVideoSrc) {
                lastAppliedVideoSrc = srcKey;
                if (Math.abs((video.playbackRate || 1.0) - cfg.defaultSpeed) > 0.01) {
                  try { video.playbackRate = cfg.defaultSpeed; } catch (_) {}
                }
              }
              if (video.loop !== !!cfg.loopVideo) {
                video.loop = !!cfg.loopVideo;
              }
            }

            if (cfg.autoCaptions && location.pathname.startsWith('/watch') && lastCaptionAttemptUrl !== location.href) {
              const ccBtn = document.querySelector(
                'button.ytp-subtitles-button, button[aria-label*="Captions" i], button[aria-label*="Subtitles" i]'
              );
              if (ccBtn) {
                const pressed = ccBtn.getAttribute('aria-pressed');
                lastCaptionAttemptUrl = location.href;
                if (pressed === 'false') {
                  try { ccBtn.click(); } catch (_) {}
                }
              }
            }
          };

          function reportVideoMetadata() {
            const url = location.href;
            const titleEl = document.querySelector(
              'h2.slim-video-information-title, .slim-video-metadata-header h2, h1.ytm-video-metadata-title, meta[property="og:title"]'
            );
            const channelEl = document.querySelector(
              '.slim-owner-channel-name, ytm-slim-owner-renderer .subhead, .ytm-channel-name, ytm-reel-player-header-renderer .channel-name'
            );

            let title = '';
            if (titleEl) {
              title = titleEl.tagName === 'META' ? (titleEl.getAttribute('content') || '') : (titleEl.textContent || '');
            }
            if (!title) {
              title = (document.title || '').replace(/\s*-\s*YouTube\s*$/i, '').trim();
            }
            const channel = channelEl ? (channelEl.textContent || '').trim() : '';

            if (url !== lastUrl || (title && title !== lastTitle) || (channel && channel !== lastChannel)) {
              if (url !== lastUrl) {
                lastUrl = url;
                lastCaptionAttemptUrl = '';
                lastAppliedVideoSrc = '';
                kickstartWatchKey = '';
                kickstartAttempts = 0;
                lastKickstartAt = 0;
                watchLoadStartedAt = Date.now();
                userPausedWatchKey = '';
                window.__tlUserPausedWatchKey = '';
                window.__tlPipUserPaused = false;
                videoReadySentUrl = '';
                if (isDedicatedWatchPage()) {
                  lastUnmutedVideoSrc = '';
                  scheduleWatchKickstarts();
                }
                if (window.TubeLiteBridge) window.TubeLiteBridge.onSpaRouteChanged(url);
              }
              lastTitle = title;
              lastChannel = channel;
              if (window.TubeLiteBridge) {
                window.TubeLiteBridge.updateVideoMeta(url, title, channel);
              }
            }
          }

          function ensureAutoUnmuted(player, video) {
            if (!video || adWasShowing || !isDedicatedWatchPage()) return;
            if (isActiveAdState(player)) return;
            if (video.paused || video.ended || video.readyState < 2) return;
            const srcKey = video.currentSrc || location.href;
            if (!srcKey || srcKey === lastUnmutedVideoSrc) return;
            if (window.__tlUserMuted) {
              lastUnmutedVideoSrc = srcKey;
              return;
            }
            const playerMuted = !!(player && typeof player.isMuted === 'function' && player.isMuted());
            if (video.muted || playerMuted) {
              try {
                if (player && typeof player.unMute === 'function') player.unMute();
                video.muted = false;
                if (video.volume === 0) video.volume = 1.0;
                // If WebView blocks unmuted playback, revert mute immediately so playback never stops
                if (video.paused && !video.ended) {
                  video.muted = true;
                  const p = video.play();
                  if (p && typeof p.catch === 'function') p.catch(() => {});
                  return;
                }
              } catch (_) {}
            }
            lastUnmutedVideoSrc = srcKey;
          }

          function reportProgress(force) {
            if (!isDedicatedWatchPage() || adWasShowing) return;
            const now = Date.now();
            if (!force && now < ignoreStaleProgressUntil) return;
            const fastMode = !!(window.__tlWatchMiniActive || window.__tlPipActive);
            const minInterval = fastMode ? 750 : 1500;
            if (!force && now - lastProgressReportAt < minInterval) return;
            const { player, video } = getActivePlayerAndVideo();
            if (!video || isActiveAdState(player)) return;
            const cur = video.currentTime;
            const dur = video.duration;
            if (!Number.isFinite(cur) || (!fastMode && cur < 1)) return;
            lastProgressReportAt = now;
            if (window.TubeLiteBridge) {
              window.TubeLiteBridge.reportPlaybackProgress(
                location.href,
                cur,
                Number.isFinite(dur) ? dur : 0
              );
            }
          }

          function playVideoSafely(player, video) {
            if (!video || video.ended || video.seeking) return;
            const pState = (player && typeof player.getPlayerState === 'function') ? player.getPlayerState() : -1;
            try {
              if (player && typeof player.playVideo === 'function' && pState !== 1 && pState !== 3) {
                player.playVideo();
              }
            } catch (_) {}
            if (video.paused && !video.seeking && pState !== 3) {
              try {
                const p = video.play();
                if (p && typeof p.catch === 'function') {
                  p.catch((err) => {
                    if (err && err.name === 'NotAllowedError') {
                      try {
                        video.muted = true;
                        const p2 = video.play();
                        if (p2 && typeof p2.catch === 'function') p2.catch(() => {});
                      } catch (_) {}
                    }
                  });
                }
              } catch (_) {}
            }
          }

          function maybeKickstartWatchVideo(player, video) {
            if (!isDedicatedWatchPage() || adWasShowing || scrubberTouchActive || root.hasAttribute('data-tubelite-native-scrub')) return;
            if (pendingPlayerTapIntent && (Date.now() - pendingPlayerTapIntent.at) < 400) return;
            if (!player && !video) return;
            if (isActiveAdState(player)) return;
            const key = location.href;
            if (!key || key === userPausedWatchKey || key === window.__tlUserPausedWatchKey || window.__tlPipUserPaused) return;
            if (key !== kickstartWatchKey) {
              kickstartWatchKey = key;
              kickstartAttempts = 0;
              lastKickstartAt = 0;
              watchLoadStartedAt = Date.now();
            }
            if (video && (video.ended || !video.paused || video.seeking)) return;
            const miniOrPip = !!(window.__tlWatchMiniActive || window.__tlPipActive);
            const inSeekResume = Date.now() < seekResumePendingUntil;
            if (!miniOrPip && !inSeekResume && video && (video.currentTime || 0) >= 3.0) return;

            const now = Date.now();
            if ((now - lastMediaSeekAt) < 200 || (now - lastDoubleTapSeekAt) < 260) return;

            const pState = (player && typeof player.getPlayerState === 'function') ? player.getPlayerState() : -1;
            if (pState === 1 && (!video || !video.paused)) return;
            if (inSeekResume && pState === 3) return;

            const inStartupWindow = (now - watchLoadStartedAt) < 15000;
            if (!miniOrPip && !inSeekResume && !inStartupWindow && kickstartAttempts >= 60) return;
            if ((now - lastKickstartAt) < 110) return;

            // Wait until either player API or a mounted <video> exists before counting attempts
            if (video && video.readyState > 0) {
              kickstartAttempts++;
            } else if (player && typeof player.playVideo === 'function') {
              kickstartAttempts++;
            }
            lastKickstartAt = now;

            // Crucial: call playVideo()/play() even when readyState === 0 so cued streams buffer immediately!
            playVideoSafely(player, video);

            // On m.youtube.com, cued state (-1, 2, 5) often sits at 0:00 until its Play control is triggered.
            if (!inSeekResume && (!video || (video.currentTime || 0) < 3.0) && pState !== 3 && (!video || video.paused) && (pState === 5 || pState === 2 || pState === -1 || kickstartAttempts >= 2)) {
              const bigPlay = document.querySelector(
                '#movie_player .ytp-large-play-button, #movie_player .ytp-play-button, ytm-custom-control .player-control-play-pause-icon, ytm-custom-control button[aria-label="Play" i], ytm-custom-control button[aria-label="Play video" i], button[aria-label="Play" i], button[aria-label="Play video" i]'
              );
              if (bigPlay && isElementVisible(bigPlay)) {
                const playLabel = ((bigPlay.getAttribute('aria-label') || '') + ' ' + (bigPlay.getAttribute('title') || '')).toLowerCase();
                if (!playLabel.includes('pause') &&
                    !playLabel.includes('autoplay') &&
                    !playLabel.includes('auto-play') &&
                    !playLabel.includes('auto play') &&
                    !playLabel.includes('playback') &&
                    !playLabel.includes('playlist') &&
                    !playLabel.includes('next') &&
                    !playLabel.includes('previous') &&
                    !playLabel.includes('replay')) {
                  triggerRobustClick(bigPlay);
                }
              }
            }
          }

          function reportPlaybackState(skipKickstart) {
            const { player, video } = getActivePlayerAndVideo();
            if (!skipKickstart) {
              maybeKickstartWatchVideo(player, video);
            }
            ensureAutoUnmuted(player, video);
            const rawPlaying = !!(video && !video.paused && !video.ended && !adWasShowing);
            const ready = !!(video && video.readyState >= 2);
            const keepLiveInTransition = !!(
              (window.__tlWatchMiniActive || window.__tlPipActive) &&
              !window.__tlPipUserPaused &&
              video &&
              !video.ended &&
              (Date.now() - (window.__tlPipChangedAt || 0) < 2500) &&
              lastPlaying === true
            );
            const isPlaying = (rawPlaying && ready) || (rawPlaying && (video.currentTime || 0) > 0) || keepLiveInTransition;
            if (isPlaying !== lastPlaying) {
              lastPlaying = isPlaying;
              if (window.TubeLiteBridge) window.TubeLiteBridge.setPlayingState(isPlaying);
              if (!isPlaying) reportProgress(true);
            }
            const postSeekGrace = !!(video && (video.seeking || (Date.now() - lastMediaSeekAt) < 420) && video.readyState >= 2);
            const isBuffering = !!(
              isDedicatedWatchPage() &&
              video &&
              !video.ended &&
              !adWasShowing &&
              !postSeekGrace &&
              location.href !== userPausedWatchKey &&
              !window.__tlPipUserPaused &&
              (video.readyState < 2 || (!video.paused && video.readyState < 3))
            );
            if (isBuffering !== lastBuffering) {
              lastBuffering = isBuffering;
              if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setBufferingState === 'function') {
                window.TubeLiteBridge.setBufferingState(isBuffering);
              }
            }
            if (video) {
              const isMuted = !!video.muted;
              if (isMuted !== lastMuted) {
                lastMuted = isMuted;
                if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setMuteState === 'function') {
                  window.TubeLiteBridge.setMuteState(isMuted);
                }
              }
              if (isPlaying && ready && videoReadySentUrl !== location.href) {
                videoReadySentUrl = location.href;
                if (window.TubeLiteBridge && typeof window.TubeLiteBridge.notifyVideoReady === 'function') {
                  window.TubeLiteBridge.notifyVideoReady();
                }
              }
            }
            if (isPlaying) {
              reportProgress(false);
            }
            if ((root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement) &&
                typeof attachControlsObserver === 'function' &&
                typeof reportPlayerControlsVisibility === 'function') {
              attachControlsObserver();
              reportPlayerControlsVisibility();
            }
          }

          function reportSwipeRefresh() {
            const isShorts = location.pathname.startsWith('/shorts');
            const isAtTop = (window.scrollY || root.scrollTop || 0) <= 2;
            if (window.TubeLiteBridge) {
              window.TubeLiteBridge.setSwipeRefreshAllowed(!isShorts && isAtTop);
            }
          }

          const VIDEO_MENU_OPEN_SELECTOR = [
            'bottom-sheet-container:not(:empty) > *',
            '.bottom-sheet-container',
            '.ytm-bottom-sheet-container',
            '.bottom-sheet-layout-content-wrapper',
            '.yt-spec-bottom-sheet-layout',
            '.ytm-bottom-sheet-layout',
            '.bottom-sheet-media-menu',
            '.menu-content',
            'ytm-bottom-sheet-renderer',
            'ytm-bottom-sheet-list-renderer',
            'yt-bottom-sheet-layout',
            'yt-sheet-view-model',
            'yt-bottom-sheet-view-model',
            'yt-contextual-sheet-layout',
            'ytm-menu-item',
            'ytm-menu-service-item-renderer',
            'ytm-menu-navigation-item-renderer',
            'ytm-multi-page-menu-renderer',
            'ytm-setting-category-collection-renderer',
            'ytm-setting-single-option-menu-renderer',
            'ytm-setting-read-only-item-renderer',
            'button.menu-item-button',
            'ytm-select',
            'ytm-option-list-renderer',
            'ytm-popup-container > *:not(style):not(script):not(tp-yt-paper-toast):not(yt-notification-action-renderer)',
            'tp-yt-paper-dialog[opened]',
            'tp-yt-iron-dropdown:not([aria-hidden="true"])',
            'ytm-dialog',
            'ytm-dialog-container:not(:empty)',
            'yt-dialog-view-model',
            'dialog[open]',
            '.ytp-settings-menu',
            '.ytp-popup',
            '.ytp-panel-menu',
            '[class*="settings-menu" i]',
            'ytm-menu-popup-renderer',
            'ytm-engagement-panel-section-list-renderer[visibility="ENGAGEMENT_PANEL_VISIBILITY_EXPANDED"]',
            '[role="dialog"]',
            '[role="menu"]',
            '[role="listbox"]',
            'button.ytp-settings-button[aria-expanded="true"]',
            'button.player-settings-icon[aria-expanded="true"]',
            '[aria-label*="Settings" i][aria-expanded="true"]'
          ].join(',');

          const VIDEO_OVERLAY_BACKDROP_SELECTOR = 'c3-overlay, .cbox, .bottom-sheet-overlay, .bottom-sheet-container-background, .dialog-backdrop, .scrim, tp-yt-iron-overlay-backdrop';

          function isMenuBoxVisible(el, vw, vh) {
            if (!el || !el.isConnected) return false;
            if (el.hasAttribute('hidden') || (el.closest && el.closest('[hidden]'))) return false;
            const st = window.getComputedStyle(el);
            if (!st || st.display === 'none' || st.visibility === 'hidden' || parseFloat(st.opacity || '1') < 0.05) {
              return false;
            }
            if (st.display === 'contents') {
              const children = el.children;
              for (let c = 0; c < children.length; c++) {
                if (isMenuBoxVisible(children[c], vw, vh)) return true;
              }
              return false;
            }
            const rect = el.getBoundingClientRect();
            if (rect.width > 20 && rect.height > 20 &&
                rect.bottom > 4 && rect.top < (vh - 4) &&
                rect.right > 4 && rect.left < (vw - 4)) {
              return true;
            }
            // Wrapper elements with position:fixed children sometimes have 0px height on host
            if (el.children && el.children.length > 0 && el.children.length <= 6) {
              for (let c = 0; c < el.children.length; c++) {
                const ch = el.children[c];
                if (ch.hasAttribute && ch.hasAttribute('hidden')) continue;
                const cr = ch.getBoundingClientRect();
                if (cr.width > 20 && cr.height > 20 &&
                    cr.bottom > 4 && cr.top < (vh - 4) &&
                    cr.right > 4 && cr.left < (vw - 4)) {
                  const cst = window.getComputedStyle(ch);
                  if (cst && cst.display !== 'none' && cst.visibility !== 'hidden' && parseFloat(cst.opacity || '1') >= 0.05) {
                    return true;
                  }
                }
              }
            }
            return false;
          }

          function hasVisibleMenuElement(nodes) {
            const vw = window.innerWidth || 1080;
            const vh = window.innerHeight || 1920;
            for (let i = 0; i < nodes.length; i++) {
              const el = nodes[i];
              if (!el || !el.isConnected) continue;
              if (el.getAttribute && el.getAttribute('aria-hidden') === 'true') continue;
              if (isMenuBoxVisible(el, vw, vh)) return true;
            }
            return false;
          }

          function isElementInsideMenuSurface(startNode) {
            if (!startNode || startNode.nodeType !== 1) return false;
            try {
              const matchedMenu = startNode.closest ? startNode.closest(VIDEO_MENU_OPEN_SELECTOR) : null;
              if (matchedMenu) {
                const vw = window.innerWidth || 1080;
                const vh = window.innerHeight || 1920;
                if (isMenuBoxVisible(matchedMenu, vw, vh)) return true;
              }
              let curr = startNode;
              for (let d = 0; d < 10 && curr && curr !== document.body && curr !== document.documentElement; d++) {
                if (curr.matches && curr.matches(VIDEO_MENU_OPEN_SELECTOR)) {
                  const vw = window.innerWidth || 1080;
                  const vh = window.innerHeight || 1920;
                  if (isMenuBoxVisible(curr, vw, vh)) return true;
                }
                const id = (curr.id || '').toLowerCase();
                const tag = (curr.tagName || '').toLowerCase();
                if (id === 'movie_player' || id === 'player-container-id' || id === 'player' ||
                    id === 'player-control-overlay' || id === 'player-control-container' ||
                    id === 'shorts-player' || id === 'shorts-container' ||
                    tag === 'video' || tag === 'ytm-custom-control' ||
                    tag === 'yt-player-controls-overlay' || tag === 'ytm-player-controls-overlay' ||
                    tag === 'ytm-player' || tag === 'ytm-watch' || tag === 'ytm-app' ||
                    tag === 'ytm-shorts-player' || tag === 'ytm-reel-video-renderer' ||
                    tag === 'ytm-shorts-page' || tag === 'shorts-page' || tag === 'ytm-shorts' ||
                    tag === 'reel-player-overlay-view-model' || tag === 'ytm-reel-player-overlay-renderer' ||
                    tag === 'yt-shorts-player-controls' || tag === 'shorts-video-view-model' ||
                    tag === 'yt-shorts-video-view-model' ||
                    (curr.classList && (curr.classList.contains('html5-video-player') ||
                     curr.classList.contains('player-container') ||
                     curr.classList.contains('player-controls-overlay') ||
                     curr.classList.contains('reel-video-in-sequence') ||
                     curr.classList.contains('reel-video-in-sequence-new') ||
                     curr.classList.contains('shorts-container')))) {
                  break;
                }
                const st = window.getComputedStyle ? window.getComputedStyle(curr) : null;
                if (st) {
                  const ov = st.overflowY;
                  if ((ov === 'auto' || ov === 'scroll') && curr.scrollHeight > curr.clientHeight + 8) {
                    return true;
                  }
                  if (st.position === 'fixed' && !curr.closest('#player-container-id, .player-container, #player-control-overlay, yt-player-controls-overlay, ytm-player-controls-overlay, #shorts-player, ytm-shorts-player, ytm-shorts-page, shorts-page, ytm-reel-video-renderer, #shorts-container, .reel-video-in-sequence, .reel-video-in-sequence-new')) {
                    const r = curr.getBoundingClientRect();
                    if (r.width >= 100 && r.height >= 60 && parseFloat(st.opacity || '1') >= 0.05) return true;
                  }
                }
                curr = curr.parentElement || (curr.getRootNode && curr.getRootNode().host) || null;
              }
            } catch (_) {}
            return false;
          }

          function detectVideoSettingsMenuOpen() {
            try {
              const fastCandidate = document.querySelector(VIDEO_MENU_OPEN_SELECTOR);
              if (fastCandidate && hasVisibleMenuElement(document.querySelectorAll(VIDEO_MENU_OPEN_SELECTOR))) {
                return true;
              }
              if (document.fullscreenElement &&
                  document.fullscreenElement.querySelector(VIDEO_MENU_OPEN_SELECTOR) &&
                  hasVisibleMenuElement(document.fullscreenElement.querySelectorAll(VIDEO_MENU_OPEN_SELECTOR))) {
                return true;
              }
              const backdropCandidate = document.querySelector(VIDEO_OVERLAY_BACKDROP_SELECTOR);
              if (backdropCandidate) {
                const backdrops = document.querySelectorAll(VIDEO_OVERLAY_BACKDROP_SELECTOR);
                const vw = window.innerWidth || 1080;
                const vh = window.innerHeight || 1920;
                for (let i = 0; i < backdrops.length; i++) {
                  const el = backdrops[i];
                  if (!el || !el.isConnected) continue;
                  if (el.hasAttribute('hidden') || el.getAttribute('aria-hidden') === 'true') continue;
                  const st = window.getComputedStyle(el);
                  if (!st || st.display === 'none' || st.visibility === 'hidden' || st.pointerEvents === 'none') continue;
                  if (parseFloat(st.opacity || '1') < 0.05) continue;
                  const rect = el.getBoundingClientRect();
                  if (rect.width > 120 && rect.height > 120 &&
                      rect.bottom > 4 && rect.top < (vh - 4) &&
                      rect.right > 4 && rect.left < (vw - 4)) {
                    return true;
                  }
                }
              }
              if (lastVideoMenuOpen === true ||
                  (Date.now() - lastUserPlayerTapAt) < 5000 ||
                  (Date.now() - lastOverflowTapAt) < 5000) {
                const deepNodes = queryAllDeep(document, VIDEO_MENU_OPEN_SELECTOR, false);
                if (deepNodes.length > 0 && hasVisibleMenuElement(deepNodes)) {
                  return true;
                }
              }
            } catch (_) {}
            return false;
          }

          function reportVideoMenuState(forceTrueIfOpen) {
            const isOpen = forceTrueIfOpen === true ? true : detectVideoSettingsMenuOpen();
            if (isOpen) {
              if (menuCloseGraceTimer) {
                clearTimeout(menuCloseGraceTimer);
                menuCloseGraceTimer = null;
              }
              if (lastVideoMenuOpen !== true) {
                lastVideoMenuOpen = true;
                if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setVideoMenuOpen === 'function') {
                  window.TubeLiteBridge.setVideoMenuOpen(true);
                }
              }
              return;
            }
            const elapsedSinceMenuTap = Date.now() - menuSurfaceInteractionAt;
            if (lastVideoMenuOpen === true && elapsedSinceMenuTap < 420) {
              if (!menuCloseGraceTimer) {
                menuCloseGraceTimer = setTimeout(() => {
                  menuCloseGraceTimer = null;
                  if (!document.hidden && isDedicatedWatchPage()) {
                    reportVideoMenuState();
                  }
                }, Math.max(80, 440 - elapsedSinceMenuTap));
              }
              return;
            }
            if (false !== lastVideoMenuOpen) {
              lastVideoMenuOpen = false;
              if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setVideoMenuOpen === 'function') {
                window.TubeLiteBridge.setVideoMenuOpen(false);
              }
            }
          }

          function isControlNodeHidden(el) {
            if (!el || !el.isConnected) return true;
            if (el.hasAttribute('hidden') || el.getAttribute('aria-hidden') === 'true' ||
                el.getAttribute('data-is-controls-hidden') === 'true') {
              return true;
            }
            if (el.classList && (
                el.classList.contains('fadeout') ||
                el.classList.contains('is-controls-hidden') ||
                el.classList.contains('ytm-autohide'))) {
              return true;
            }
            if (el.style && el.style.opacity !== '' && parseFloat(el.style.opacity) < 0.12) {
              return true;
            }
            const st = window.getComputedStyle ? window.getComputedStyle(el) : null;
            if (!st || st.display === 'none' || st.visibility === 'hidden' ||
                st.pointerEvents === 'none' || parseFloat(st.opacity || '1') < 0.12) {
              return true;
            }
            return false;
          }

          function detectPlayerControlsVisible() {
            try {
              if (!isDedicatedWatchPage() || root.getAttribute('data-tubelite-locked') === 'true') {
                return false;
              }
              const mobileSelectors = '#player-control-overlay, ytm-custom-control, ytm-player-controls-overlay, yt-player-controls-overlay, .player-controls-overlay, #player-control-container';
              const mobileNodes = document.querySelectorAll(mobileSelectors);
              let hasMountedMobileHost = false;
              for (let i = 0; i < mobileNodes.length; i++) {
                const node = mobileNodes[i];
                if (!node || !node.isConnected) continue;
                const nst = window.getComputedStyle ? window.getComputedStyle(node) : null;
                if (!nst || nst.display === 'none') continue;
                hasMountedMobileHost = true;
                if (isControlNodeHidden(node)) {
                  return false;
                }
                const inner = node.querySelectorAll('.player-controls-content, .player-controls-middle, .player-controls-bottom');
                for (let j = 0; j < inner.length; j++) {
                  const child = inner[j];
                  const cst = window.getComputedStyle ? window.getComputedStyle(child) : null;
                  if (cst && cst.display !== 'none' && isControlNodeHidden(child)) {
                    return false;
                  }
                }
              }
              if (hasMountedMobileHost) {
                for (let i = 0; i < mobileNodes.length; i++) {
                  const r = mobileNodes[i].getBoundingClientRect ? mobileNodes[i].getBoundingClientRect() : null;
                  if (r && r.width > 20 && r.height > 20) return true;
                }
                return false;
              }

              const player = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
              if (!player) return false;
              if (player.classList.contains('ytp-autohide') || player.classList.contains('ytp-autohide-active')) {
                return false;
              }
              const chromeBottom = player.querySelector('.ytp-chrome-bottom');
              if (chromeBottom) {
                const bst = window.getComputedStyle ? window.getComputedStyle(chromeBottom) : null;
                if (!bst || bst.display === 'none' || bst.visibility === 'hidden' || parseFloat(bst.opacity || '1') < 0.12) {
                  return false;
                }
                const br = chromeBottom.getBoundingClientRect();
                if (br.width > 20 && br.height > 10) return true;
              }
              return false;
            } catch (_) {
              return false;
            }
          }

          function reportPlayerControlsVisibility() {
            const inLandscape = root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement;
            if (!inLandscape || !isDedicatedWatchPage()) return;
            const visible = detectPlayerControlsVisible();
            if (visible !== lastControlsVisible) {
              lastControlsVisible = visible;
              if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setPlayerControlsVisible === 'function') {
                window.TubeLiteBridge.setPlayerControlsVisible(visible);
              }
            }
          }

          function attachControlsObserver() {
            try {
              const targets = document.querySelectorAll(
                '#player-control-overlay, ytm-custom-control, ytm-player-controls-overlay, yt-player-controls-overlay, .player-controls-overlay, #movie_player'
              );
              if (!targets || targets.length === 0) return;
              let sig = '';
              for (let i = 0; i < targets.length; i++) {
                const el = targets[i];
                sig += (el.tagName || '') + '#' + (el.id || '') + '|';
              }
              if (controlsObserver && sig === observedControlsSignature) return;
              if (controlsObserver) {
                controlsObserver.disconnect();
              }
              observedControlsSignature = sig;
              controlsObserver = new MutationObserver(() => {
                reportPlayerControlsVisibility();
              });
              for (let i = 0; i < targets.length; i++) {
                controlsObserver.observe(targets[i], {
                  subtree: true,
                  attributes: true,
                  attributeFilter: ['class', 'style', 'hidden', 'aria-hidden', 'data-is-controls-hidden']
                });
              }
            } catch (_) {}
          }

          function scheduleControlsVisibilityCheck() {
            const inLandscape = root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement;
            if (!inLandscape || !isDedicatedWatchPage()) return;
            for (let i = 0; i < controlsCheckTimers.length; i++) {
              clearTimeout(controlsCheckTimers[i]);
            }
            controlsCheckTimers = [];
            reportPlayerControlsVisibility();
            [20, 90, 240].forEach((ms) => {
              const id = setTimeout(() => {
                if (!document.hidden && isDedicatedWatchPage()) {
                  attachControlsObserver();
                  reportPlayerControlsVisibility();
                }
              }, ms);
              controlsCheckTimers.push(id);
            });
          }

          window.__tlDetectPlayerControlsVisible = detectPlayerControlsVisible;
          window.__tlReportControlsVisibility = function() {
            attachControlsObserver();
            reportPlayerControlsVisibility();
          };

          window.__tubeliteClearUserPause = function() {
            userPausedWatchKey = '';
            window.__tlUserPausedWatchKey = '';
            window.__tlPipUserPaused = false;
            window.__tlExplicitPlayTapAt = Date.now();
          };

          window.__tubeliteSeekTo = function(targetSec) {
            if ((Date.now() - (window.__tlLastUserSeekAt || 0)) < 10000) {
              return true;
            }
            const { player, video } = getActivePlayerAndVideo();
            if (!video) return false;
            let sec = Number(targetSec) || 0;
            if (sec < 0) return false;
            if (video.readyState >= 1) {
              try {
                const dur = Number.isFinite(video.duration) ? video.duration : 0;
                if (dur > 3) sec = Math.min(dur - 1.5, sec);
                if (player && typeof player.seekTo === 'function') {
                  player.seekTo(sec, true);
                } else {
                  video.currentTime = sec;
                }
                if (isDedicatedWatchPage() &&
                    location.href !== userPausedWatchKey &&
                    location.href !== window.__tlUserPausedWatchKey &&
                    !window.__tlPipUserPaused &&
                    video.paused && !video.ended && !video.seeking) {
                  playVideoSafely(player, video);
                }
                return true;
              } catch (_) {
                return false;
              }
            }
            return false;
          };

          function isBrandRedColor(raw) {
            if (!raw || typeof raw !== 'string') return false;
            const c = raw.trim().toLowerCase();
            if (!c || c === 'none' || c === 'transparent' || c === 'currentcolor') return false;
            if (c === 'red' || c === '#f00' || c === '#ff0000' || c === '#ff0033' || c === '#f03' ||
                c === '#cc0000' || c === '#c00' || c === '#e62117' || c === '#ff4e45' || c === '#ff1a47' ||
                c === '#fe0000' || c === '#e1002d' || c === '#ea0029' || c === '#ff2791' || c === '#ff2a85' || c === '#ff0066') {
              return true;
            }
            const m = c.match(/^rgba?\(\s*(\d+)\s*[,\s]\s*(\d+)\s*[,\s]\s*(\d+)/);
            if (m) {
              const r = parseInt(m[1], 10);
              const g = parseInt(m[2], 10);
              const b = parseInt(m[3], 10);
              return r >= 180 && g <= 85 && b <= 170 && r >= (b + 50);
            }
            return false;
          }

          let brandingDirty = true;

          function isNeutralSvgPaint(raw) {
            if (!raw || typeof raw !== 'string') return false;
            const c = raw.trim().toLowerCase();
            return c === 'none' || c === 'transparent' || c === 'currentcolor' ||
              c === '#fff' || c === '#ffffff' || c === 'white' ||
              c === '#000' || c === '#000000' || c === 'black' ||
              c === '#0f0f0f' || c === '#f1f1f1' || c === '#aaaaaa' || c === '#606060' || c === 'inherit';
          }

          function recolorYouTubeRedToBlue(force) {
            try {
              const now = Date.now();
              if (!force && (scrubberTouchActive || root.hasAttribute('data-tubelite-native-scrub') || (now - lastRecolorAt) < 320)) return;
              lastRecolorAt = now;
              brandingDirty = false;
              const BLUE_PRIMARY = '#0D6EFD';
              const BLUE_FILTER = 'hue-rotate(218deg) saturate(1.18)';
              const rootSvgs = document.querySelectorAll('svg:not([data-tl-blue-done])');
              const paintChildTags = 'g, path, rect, circle, polygon, ellipse, use, stop';
              const recolorNode = function(el, inNudgeLogo) {
                const fillAttr = el.getAttribute && el.getAttribute('fill');
                const strokeAttr = el.getAttribute && el.getAttribute('stroke');
                const stopAttr = el.getAttribute && el.getAttribute('stop-color');
                const inlineFill = el.style ? el.style.fill : '';
                const inlineStop = el.style ? el.style.stopColor : '';
                const inlineColor = el.style ? el.style.color : '';

                const attrHit = isBrandRedColor(fillAttr) || isBrandRedColor(inlineFill) ||
                  isBrandRedColor(strokeAttr) || isBrandRedColor(stopAttr) ||
                  isBrandRedColor(inlineStop) || isBrandRedColor(inlineColor);

                let compFill = '', compStroke = '', compStop = '', compColor = '';
                if (!attrHit && inNudgeLogo && !isNeutralSvgPaint(fillAttr) && !isNeutralSvgPaint(inlineFill)) {
                  try {
                    const computed = window.getComputedStyle(el);
                    if (computed) {
                      compFill = computed.fill;
                      compStroke = computed.stroke;
                      compStop = computed.stopColor;
                      compColor = computed.color;
                    }
                  } catch (_) {}
                }

                if (isBrandRedColor(fillAttr) || isBrandRedColor(inlineFill) || isBrandRedColor(compFill)) {
                  if (el.setAttribute && fillAttr) el.setAttribute('fill', BLUE_PRIMARY);
                  if (el.style) el.style.setProperty('fill', BLUE_PRIMARY, 'important');
                }
                if (isBrandRedColor(strokeAttr) || isBrandRedColor(compStroke)) {
                  if (el.setAttribute && strokeAttr) el.setAttribute('stroke', BLUE_PRIMARY);
                  if (el.style) el.style.setProperty('stroke', BLUE_PRIMARY, 'important');
                }
                if (isBrandRedColor(stopAttr) || isBrandRedColor(inlineStop) || isBrandRedColor(compStop)) {
                  if (el.setAttribute && stopAttr) el.setAttribute('stop-color', BLUE_PRIMARY);
                  if (el.style) el.style.setProperty('stop-color', BLUE_PRIMARY, 'important');
                }
                if (isBrandRedColor(inlineColor) || isBrandRedColor(compColor)) {
                  if (el.style) el.style.setProperty('color', BLUE_PRIMARY, 'important');
                }
              };
              for (let i = 0; i < rootSvgs.length; i++) {
                const svg = rootSvgs[i];
                const inNudgeLogo = !!(svg.closest && svg.closest('ytm-feed-nudge-renderer, feed-nudge-view-model, .feed-nudge, ytm-empty-state-renderer, ytm-search-nudge-renderer, ytm-logo, ytm-mobile-topbar-renderer, .ytp-large-play-button'));
                recolorNode(svg, inNudgeLogo);
                const inner = svg.querySelectorAll(paintChildTags);
                for (let j = 0; j < inner.length; j++) {
                  recolorNode(inner[j], inNudgeLogo);
                }
                if (svg.dataset) {
                  svg.dataset.tlBlueDone = '1';
                }
              }

              // Recolor red YouTube logo/nudge <img> or <canvas> elements only when unprocessed nudge/logo exists
              const uncoloredNudgeHost = document.querySelector(
                'ytm-feed-nudge-renderer:not([data-tl-nudge-done]), feed-nudge-view-model:not([data-tl-nudge-done]), .feed-nudge:not([data-tl-nudge-done]), ytm-empty-state-renderer:not([data-tl-nudge-done]), ytm-search-nudge-renderer:not([data-tl-nudge-done]), yt-animated-icon:not([data-tl-nudge-done]), img[src*="youtube.com/img" i]:not([data-tl-blue-img]), img[src*="youtube.com/yts" i]:not([data-tl-blue-img])'
              );
              if (uncoloredNudgeHost) {
                document.querySelectorAll(
                  'ytm-feed-nudge-renderer:not([data-tl-nudge-done]), feed-nudge-view-model:not([data-tl-nudge-done]), .feed-nudge:not([data-tl-nudge-done]), ytm-empty-state-renderer:not([data-tl-nudge-done]), ytm-search-nudge-renderer:not([data-tl-nudge-done]), yt-animated-icon:not([data-tl-nudge-done])'
                ).forEach(h => { if (h.dataset) h.dataset.tlNudgeDone = '1'; });
                const nudgeMedia = queryAllDeep(
                  document,
                  'ytm-feed-nudge-renderer img:not([data-tl-blue-img]), feed-nudge-view-model img:not([data-tl-blue-img]), .feed-nudge img:not([data-tl-blue-img]), ytm-empty-state-renderer img:not([data-tl-blue-img]), ytm-search-nudge-renderer img:not([data-tl-blue-img]), ytm-message-renderer img:not([data-tl-blue-img]), [class*="nudge" i] img:not([data-tl-blue-img]), yt-animated-icon canvas:not([data-tl-blue-img]), [class*="nudge" i] canvas:not([data-tl-blue-img]), img[src*="youtube.com/img" i]:not([data-tl-blue-img]), img[src*="youtube.com/yts" i]:not([data-tl-blue-img]), img[src^="data:image/svg"]:not([data-tl-blue-img])',
                  false
                );
                for (let i = 0; i < nudgeMedia.length; i++) {
                  const media = nudgeMedia[i];
                  if (!media.style) continue;
                  if (media.tagName === 'CANVAS') {
                    media.style.setProperty('filter', BLUE_FILTER, 'important');
                    if (media.dataset) media.dataset.tlBlueImg = '1';
                    continue;
                  }
                  const src = ((media.getAttribute && media.getAttribute('src')) || '').toLowerCase();
                  if (src.includes('/vi/') || src.includes('/vi_webp/') || src.includes('ggpht.com') || src.includes('googleusercontent.com')) {
                    if (media.dataset) media.dataset.tlBlueImg = '1';
                    continue;
                  }
                  const inNudge = !!(media.closest && media.closest('ytm-feed-nudge-renderer, feed-nudge-view-model, .feed-nudge, ytm-empty-state-renderer, ytm-search-nudge-renderer, ytm-message-renderer, [class*="nudge" i]'));
                  const isLogoAsset = inNudge || src.includes('gstatic.com/youtube') || src.includes('youtube.com/img') || src.includes('youtube.com/yts') ||
                    src.includes('youtube_logo') || src.includes('yt_logo') || src.includes('logo') || src.includes('promos/growth/yt') ||
                    (src.startsWith('data:image/svg') && (src.includes('f00') || src.includes('ff00') || src.includes('255,0') || src.includes('255%2c0')));
                  if (isLogoAsset) {
                    media.style.setProperty('filter', BLUE_FILTER, 'important');
                  }
                  if (media.dataset) media.dataset.tlBlueImg = '1';
                }
              }

              // Handle any CSS background-image logo or inline/gradient red-magenta background inside nudges & chaptered progress bars
              const BLUE_GRADIENT = 'linear-gradient(90deg, #0D6EFD 0%, #389BFF 100%)';
              const progressSelector = '.ytp-play-progress, .ytp-swatch-background-color, .ytp-scrubber-button, .ytm-progress-bar-played, .progress-bar-played, .ytProgressBarLineProgressBarPlayed, .ytChapteredProgressBarChapteredPlayerBarFill, .ytProgressBarChaptersProgressBarPlayed, .ytProgressBarChapteredProgressBarPlayed, [class*="ChapteredPlayerBarFill" i], [class*="Chapter" i] [class*="Played" i], .ytProgressBarPlayheadProgressBarPlayheadDot, .resume-playback-progress-bar';
              const bgTargets = queryAllDeep(
                document,
                'ytm-feed-nudge-renderer [style]:not([data-tl-blue-bg]), feed-nudge-view-model [style]:not([data-tl-blue-bg]), [class*="nudge" i] [style]:not([data-tl-blue-bg]), ' + progressSelector,
                false
              );
              const redGradientRe = /rgb\(\s*255\s*,\s*(?:0|39)\s*,|rgba\(\s*255\s*,\s*(?:0|39)\s*,|#f00|#f03|#ff00|#ff27|#ff2a/i;
              for (let i = 0; i < bgTargets.length; i++) {
                const el = bgTargets[i];
                if (!el || !el.style) continue;
                const isProgressBarNode = !!(el.matches && el.matches(progressSelector));
                const inlineBg = el.style.backgroundColor || '';
                const inlineBgImg = el.style.backgroundImage || '';
                const inlineBgFull = el.style.background || '';
                const hasInlineRed = isBrandRedColor(inlineBg) ||
                  (inlineBgImg && inlineBgImg.indexOf('#0D6EFD') === -1 && redGradientRe.test(inlineBgImg)) ||
                  (inlineBgFull && inlineBgFull.indexOf('#0D6EFD') === -1 && redGradientRe.test(inlineBgFull));
                if (hasInlineRed) {
                  el.style.setProperty('background-color', BLUE_PRIMARY, 'important');
                  el.style.setProperty('background-image', BLUE_GRADIENT, 'important');
                } else {
                  let compBg = '';
                  let compBgImg = '';
                  try {
                    const compStyle = window.getComputedStyle(el);
                    compBg = compStyle.backgroundColor || '';
                    compBgImg = compStyle.backgroundImage || '';
                  } catch (_) {}
                  if (isBrandRedColor(compBg) ||
                      (compBgImg && compBgImg !== 'none' && compBgImg.indexOf('#0D6EFD') === -1 && compBgImg.indexOf('13, 110, 253') === -1 && redGradientRe.test(compBgImg))) {
                    el.style.setProperty('background-color', BLUE_PRIMARY, 'important');
                    el.style.setProperty('background-image', BLUE_GRADIENT, 'important');
                  }
                }
                if (!isProgressBarNode && inlineBgImg && inlineBgImg !== 'none' &&
                    (inlineBgImg.includes('youtube') || inlineBgImg.includes('logo') || inlineBgImg.includes('gstatic') || inlineBgImg.includes('f00') || inlineBgImg.includes('ff00'))) {
                  el.style.setProperty('filter', BLUE_FILTER, 'important');
                }
                if (!isProgressBarNode && el.dataset) el.dataset.tlBlueBg = '1';
              }
            } catch (_) {}
          }

          function applyTubeLiteBranding(force) {
            try {
              if (document.title) {
                const trimmedTitle = document.title.trim();
                if (trimmedTitle.toLowerCase() === 'youtube') {
                  document.title = 'TubeLite';
                } else if (/\s*-\s*YouTube\s*$/i.test(trimmedTitle)) {
                  document.title = trimmedTitle.replace(/\s*-\s*YouTube\s*$/i, ' - TubeLite');
                }
              }
            } catch (_) {}
            if (force || brandingDirty) {
              recolorYouTubeRedToBlue(!!force);
            }
          }

          let spaDeferredTimer = null;
          let watchKickstartTimers = [];
          function cancelWatchKickstarts() {
            for (let i = 0; i < watchKickstartTimers.length; i++) {
              clearTimeout(watchKickstartTimers[i]);
            }
            watchKickstartTimers = [];
          }
          function scheduleWatchKickstarts() {
            cancelWatchKickstarts();
            if (!isDedicatedWatchPage()) return;
            const targetHref = location.href;
            [0, 120, 260, 460, 720, 1100, 1650, 2400, 3400, 4800, 6800, 9500].forEach((ms) => {
              const id = setTimeout(() => {
                if (location.href !== targetHref || !isDedicatedWatchPage()) return;
                if (targetHref === userPausedWatchKey || targetHref === window.__tlUserPausedWatchKey || window.__tlPipUserPaused) return;
                handleVideoAdsFast();
                reportPlaybackState();
              }, ms);
              watchKickstartTimers.push(id);
            });
          }

          function onSpaNavigationFast() {
            brandingDirty = true;
            kickstartWatchKey = '';
            kickstartAttempts = 0;
            lastKickstartAt = 0;
            watchLoadStartedAt = Date.now();
            userPausedWatchKey = '';
            window.__tlUserPausedWatchKey = '';
            window.__tlPipUserPaused = false;
            videoReadySentUrl = '';
            lastVideoMenuOpen = null;
            lastControlsVisible = null;
            observedControlsSignature = '';
            reportVideoMenuState();
            attachControlsObserver();
            reportPlayerControlsVisibility();
            if (isDedicatedWatchPage()) {
              lastUnmutedVideoSrc = '';
              scheduleWatchKickstarts();
            }
            reportVideoMetadata();
            handleVideoAdsFast();
            reportSwipeRefresh();
            if (spaDeferredTimer) clearTimeout(spaDeferredTimer);
            spaDeferredTimer = setTimeout(() => {
              spaDeferredTimer = null;
              applyTubeLiteBranding(true);
              dismissSignInPrompts();
              scanFeedAds();
              if (typeof window.__tubeliteSyncSubscribeButtons === 'function') {
                window.__tubeliteSyncSubscribeButtons();
              }
              window.__tubeliteEnforceFeedPlayback();
              window.__tubeliteApplyPlayerSettings(false);
              reportVideoMetadata();
              reportPlaybackState();
              reportVideoMenuState();
              attachControlsObserver();
              reportPlayerControlsVisibility();
            }, 220);
          }

          window.__tubeliteSyncAll = function() {
            applyTubeLiteBranding(true);
            dismissSignInPrompts();
            handleVideoAdsFast();
            scanFeedAds();
            if ((Date.now() - lastOverflowTapAt) < 4800 || activeInjectedMenuBtn) {
              injectDownloadMenuItem();
            }
            if (typeof window.__tubeliteSyncSubscribeButtons === 'function') {
              window.__tubeliteSyncSubscribeButtons();
            }
            window.__tubeliteEnforceFeedPlayback();
            window.__tubeliteApplyPlayerSettings(false);
            reportVideoMetadata();
            reportPlaybackState();
            reportSwipeRefresh();
            reportVideoMenuState();
            attachControlsObserver();
            reportPlayerControlsVisibility();
          };

          let debouncedMenuTimer = null;
          function scheduleDebouncedMenuCheck() {
            if (debouncedMenuTimer || !isDedicatedWatchPage()) return;
            const inLandscape = root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement;
            if (!inLandscape && lastVideoMenuOpen !== true &&
                (Date.now() - lastUserPlayerTapAt) > 5500 &&
                (Date.now() - lastOverflowTapAt) > 5500) {
              return;
            }
            debouncedMenuTimer = setTimeout(() => {
              debouncedMenuTimer = null;
              if (!document.hidden && isDedicatedWatchPage()) {
                reportVideoMenuState();
              }
            }, 130);
          }

          function onRootMutations(mutationsList) {
            // Fast-path exit on high-frequency scrubber/time/caption/double-tap ripple DOM updates inside the video player
            if (mutationsList && mutationsList.length > 0 && mutationsList.length <= 24) {
              let allInPlayer = true;
              for (let i = 0; i < mutationsList.length; i++) {
                const t = mutationsList[i].target;
                if (!t || typeof t.closest !== 'function' ||
                    !t.closest('#movie_player, .html5-video-player, #player-container-id, .player-container, #player-control-overlay, ytm-custom-control, ytm-player-controls-overlay, yt-player-controls-overlay, .player-controls-overlay, ytm-player')) {
                  allInPlayer = false;
                  break;
                }
              }
              if (allInPlayer) {
                if (root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement) {
                  scheduleControlsVisibilityCheck();
                }
                return;
              }
            }
            if (mutationsList && mutationsList.length > 0) {
              let hasAdded = false;
              for (let i = 0; i < mutationsList.length; i++) {
                if (mutationsList[i].addedNodes && mutationsList[i].addedNodes.length > 0) {
                  brandingDirty = true;
                  hasAdded = true;
                  break;
                }
              }
              if (hasAdded) {
                applyNotInterestedFeedFilter();
              }
            }
            scheduleDebouncedMenuCheck();
            if (root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement) {
              scheduleControlsVisibilityCheck();
            }
            if (scrubberTouchActive || root.hasAttribute('data-tubelite-native-scrub')) return;
            if (rafPending || throttleTimer) return;
            rafPending = true;
            throttleTimer = setTimeout(() => {
              throttleTimer = null;
              requestAnimationFrame(() => {
                rafPending = false;
                if (document.hidden ||
                    scrubberTouchActive ||
                    root.hasAttribute('data-tubelite-native-scrub') ||
                    document.documentElement.hasAttribute('data-tubelite-zoom-active') ||
                    Date.now() < (window.__tlTransitionPauseUntil || 0)) {
                  return;
                }
                if (brandingDirty) {
                  applyTubeLiteBranding(false);
                }
                dismissSignInPrompts();
                scanFeedAds();
                if ((Date.now() - lastOverflowTapAt) < 4800 || activeInjectedMenuBtn) {
                  injectDownloadMenuItem();
                }
                handleVideoAdsFast();
                if (!isDedicatedWatchPage()) {
                  window.__tubeliteEnforceFeedPlayback();
                }
              });
            }, isDedicatedWatchPage() ? 1100 : 480);
          }

          // Notify Android immediately (0ms microtask) on SPA navigation while deferring cosmetic scans.
          const origPushState = history.pushState;
          history.pushState = function() {
            origPushState.apply(this, arguments);
            Promise.resolve().then(onSpaNavigationFast);
          };
          const origReplaceState = history.replaceState;
          history.replaceState = function() {
            origReplaceState.apply(this, arguments);
            Promise.resolve().then(onSpaNavigationFast);
          };
          window.addEventListener('popstate', () => Promise.resolve().then(onSpaNavigationFast));
          window.addEventListener('yt-navigate-start', () => {
            kickstartWatchKey = '';
            kickstartAttempts = 0;
            lastKickstartAt = 0;
            watchLoadStartedAt = Date.now();
          });
          window.addEventListener('yt-navigate-finish', () => Promise.resolve().then(onSpaNavigationFast));
          window.addEventListener('state-navigateend', () => Promise.resolve().then(onSpaNavigationFast));
          window.addEventListener('yt-player-updated', () => {
            lastKickstartAt = 0;
            handleVideoAdsFast();
            reportPlaybackState();
          });
          window.addEventListener('scroll', reportSwipeRefresh, { passive: true });
          let lastWatchVideoSrc = '';
          document.addEventListener('play', (e) => {
            const cfg = window.__tubeliteSettings;
            const target = e.target;
            if (!window.__tlIsWatchContainer &&
                !isDedicatedWatchPage() &&
                isInlineFeedPreviewVideo(target) &&
                (window.__tubeliteMiniActive || (cfg && !cfg.playbackInFeeds))) {
              if (target && typeof target.pause === 'function') {
                try {
                  target.autoplay = false;
                  if (typeof window.__tlOrigMediaPause === 'function') {
                    window.__tlOrigMediaPause.call(target);
                  } else {
                    target.pause();
                  }
                  if (cfg && !cfg.playbackInFeeds && target.readyState >= 1 && target.currentTime > 0) {
                    target.currentTime = 0;
                  }
                } catch (_) {}
              }
              return;
            }
            if (isDedicatedWatchPage() &&
                !adWasShowing &&
                !window.__tlIsAdShowing &&
                target &&
                target.tagName === 'VIDEO' &&
                !window.__tlWatchMiniActive &&
                !window.__tlPipActive &&
                (location.href === userPausedWatchKey || location.href === window.__tlUserPausedWatchKey) &&
                (Date.now() - (window.__tlExplicitPlayTapAt || 0)) > 1500) {
              try {
                if (typeof window.__tlOrigMediaPause === 'function') {
                  window.__tlOrigMediaPause.call(target);
                } else {
                  target.pause();
                }
              } catch (_) {}
              return;
            }
            handleVideoAdsFast();
            window.__tubeliteApplyPlayerSettings(false);
            reportPlaybackState();
          }, true);
          document.addEventListener('loadedmetadata', (e) => {
            const tgt = e.target;
            if (tgt && tgt.tagName === 'VIDEO' && isDedicatedWatchPage()) {
              const nextSrc = tgt.currentSrc || tgt.src || '';
              if (nextSrc && lastWatchVideoSrc && nextSrc !== lastWatchVideoSrc) {
                userPausedWatchKey = '';
                window.__tlUserPausedWatchKey = '';
                window.__tlPipUserPaused = false;
                kickstartAttempts = 0;
                watchLoadStartedAt = Date.now();
              }
              if (nextSrc) lastWatchVideoSrc = nextSrc;
            }
            lastKickstartAt = 0;
            handleVideoAdsFast();
            window.__tubeliteApplyPlayerSettings(false);
            reportPlaybackState();
          }, true);
          document.addEventListener('loadeddata', () => {
            lastKickstartAt = 0;
            handleVideoAdsFast();
            reportPlaybackState();
          }, true);
          function clearSeekResumeTimer() {
            if (seekResumeTimer) {
              clearTimeout(seekResumeTimer);
              seekResumeTimer = null;
            }
          }
          function scheduleCleanSeekResume(delayMs) {
            clearSeekResumeTimer();
            const targetHref = location.href;
            seekResumeTimer = setTimeout(() => {
              seekResumeTimer = null;
              if (location.href !== targetHref || !isDedicatedWatchPage() || adWasShowing ||
                  targetHref === userPausedWatchKey || targetHref === window.__tlUserPausedWatchKey ||
                  window.__tlPipUserPaused) {
                return;
              }
              const latest = getActivePlayerAndVideo();
              if (latest.video && latest.video.paused && !latest.video.seeking &&
                  !latest.video.ended && latest.video.readyState >= 2 &&
                  !isActiveAdState(latest.player) && Date.now() < seekResumePendingUntil) {
                playVideoSafely(latest.player, latest.video);
              }
            }, delayMs);
          }
          document.addEventListener('canplay', () => {
            lastKickstartAt = 0;
            handleVideoAdsFast();
            window.__tubeliteApplyPlayerSettings(false);
            if (isDedicatedWatchPage() &&
                !adWasShowing &&
                Date.now() < seekResumePendingUntil &&
                location.href !== userPausedWatchKey &&
                location.href !== window.__tlUserPausedWatchKey &&
                !window.__tlPipUserPaused) {
              const { player, video } = getActivePlayerAndVideo();
              if (video && video.paused && !video.seeking && !video.ended) {
                playVideoSafely(player, video);
              }
            }
            reportPlaybackState(false);
          }, true);
          document.addEventListener('seeking', (e) => {
            const tgt = e.target;
            if (!tgt || tgt.tagName !== 'VIDEO' || !isDedicatedWatchPage()) return;
            clearSeekResumeTimer();
            const now = Date.now();
            lastMediaSeekAt = now;
            window.__tlLastUserSeekAt = now;
            const explicitPauseRecent = (now - lastExplicitPauseBtnAt) < 1500;
            const autoGuessedPause = (now - lastNonSeekPauseSetAt) < 1500 && !explicitPauseRecent;
            if (autoGuessedPause) {
              userPausedWatchKey = '';
              window.__tlUserPausedWatchKey = '';
            }
            if (!explicitPauseRecent &&
                location.href !== userPausedWatchKey &&
                location.href !== window.__tlUserPausedWatchKey &&
                !window.__tlPipUserPaused) {
              seekResumePendingUntil = now + 8000;
              lastKickstartAt = 0;
            }
          }, true);
          document.addEventListener('seeked', (e) => {
            const tgt = e.target;
            if (!tgt || tgt.tagName !== 'VIDEO' || !isDedicatedWatchPage()) return;
            const now = Date.now();
            lastMediaSeekAt = now;
            window.__tlLastUserSeekAt = now;
            lastKickstartAt = 0;
            const activeScrub = !!(scrubberTouchActive || root.hasAttribute('data-tubelite-native-scrub'));
            if (scrubCommitHold && Math.abs((tgt.currentTime || 0) - scrubCommitHold.target) <= 2.5) {
              if (scrubCommitHideTimer) {
                clearTimeout(scrubCommitHideTimer);
                scrubCommitHideTimer = null;
              }
              scrubCommitHold = null;
              setTimeout(() => {
                if (!barScrubState && !scrubCommitHold) hideOnlineScrubHud();
              }, 90);
            }
            if (!activeScrub) {
              handleVideoAdsFast();
            }
            if (!adWasShowing &&
                !window.__tlPipUserPaused &&
                location.href !== userPausedWatchKey &&
                location.href !== window.__tlUserPausedWatchKey &&
                (now - lastExplicitPauseBtnAt) > 1500) {
              const { video } = getActivePlayerAndVideo();
              if (video && video.paused && !video.ended) {
                seekResumePendingUntil = now + 5000;
                if (!activeScrub) {
                  scheduleCleanSeekResume(160);
                }
              }
            }
            reportPlaybackState(activeScrub);
          }, true);
          document.addEventListener('playing', () => {
            clearSeekResumeTimer();
            seekResumePendingUntil = 0;
            handleVideoAdsFast();
            reportPlaybackState(true);
          }, true);
          document.addEventListener('waiting', () => {
            reportPlaybackState(true);
          }, true);
          document.addEventListener('volumechange', () => {
            reportPlaybackState(true);
          }, true);
          document.addEventListener('durationchange', handleVideoAdsFast, true);
          document.addEventListener('timeupdate', () => {
            if (scrubberTouchActive || root.hasAttribute('data-tubelite-native-scrub')) return;
            const now = Date.now();
            if ((now - lastTimeUpdateCheckAt) < 250) return;
            lastTimeUpdateCheckAt = now;
            if (adWasShowing) handleVideoAdsFast();
            if (window.__tlWatchMiniActive || window.__tlPipActive) {
              reportProgress(false);
            }
          }, true);
          document.addEventListener('pause', () => {
            if (isDedicatedWatchPage() && !adWasShowing) {
              const { player, video } = getActivePlayerAndVideo();
              const miniOrPip = !!(window.__tlWatchMiniActive || window.__tlPipActive);
              const nearVideoEnd = !!(video && Number.isFinite(video.duration) && video.duration > 1 && video.currentTime >= (video.duration - 0.35));
              const nowPause = Date.now();
              const actionProtected = nowPause < (window.__tlProtectPlaybackUntil || 0) &&
                (nowPause - lastExplicitPauseBtnAt) >= 1500 &&
                !window.__tlPipUserPaused;
              const isSeekPause = !!(video && video.seeking) ||
                (nowPause - lastMediaSeekAt) < 2200 ||
                (nowPause - lastDoubleTapSeekAt) < 2200 ||
                nowPause < seekResumePendingUntil;
              if ((miniOrPip || actionProtected) && !window.__tlPipUserPaused && video && !video.ended && !nearVideoEnd) {
                const targetHref = location.href;
                [50, 200].forEach((delayMs) => {
                  setTimeout(() => {
                    if (location.href !== targetHref) return;
                    if (!actionProtected && !window.__tlWatchMiniActive && !window.__tlPipActive) return;
                    if (window.__tlPipUserPaused || targetHref === userPausedWatchKey || targetHref === window.__tlUserPausedWatchKey) return;
                    const latest = getActivePlayerAndVideo();
                    if (latest.video && latest.video.paused && !latest.video.seeking && !latest.video.ended && !isActiveAdState(latest.player)) {
                      playVideoSafely(latest.player, latest.video);
                    }
                  }, delayMs);
                });
              } else if (!isSeekPause && video && !video.ended && !nearVideoEnd &&
                  (nowPause - (window.__tlExplicitPlayTapAt || 0)) >= 1500 &&
                  ((nowPause - lastExplicitPauseBtnAt) < 1500 ||
                   ((nowPause - lastUserPlayerTapAt) < 1000 && (video.currentTime || 0) > 0.15))) {
                userPausedWatchKey = location.href;
                window.__tlUserPausedWatchKey = location.href;
                if ((nowPause - lastExplicitPauseBtnAt) >= 1500) {
                  lastNonSeekPauseSetAt = nowPause;
                } else {
                  seekResumePendingUntil = 0;
                }
                clearSeekResumeTimer();
                cancelWatchKickstarts();
              } else if (video && !video.ended && !nearVideoEnd &&
                  location.href !== userPausedWatchKey &&
                  location.href !== window.__tlUserPausedWatchKey &&
                  !window.__tlPipUserPaused) {
                const targetHref = location.href;
                setTimeout(() => {
                  if (location.href !== targetHref || !isDedicatedWatchPage() ||
                      targetHref === userPausedWatchKey || targetHref === window.__tlUserPausedWatchKey) return;
                  const latest = getActivePlayerAndVideo();
                  if (latest.video && latest.video.paused && !latest.video.seeking && !latest.video.ended &&
                      (Date.now() - lastMediaSeekAt) >= 280 && (Date.now() - lastDoubleTapSeekAt) >= 320 &&
                      !isActiveAdState(latest.player)) {
                    lastKickstartAt = 0;
                    maybeKickstartWatchVideo(latest.player, latest.video);
                  }
                }, 120);
              }
            }
            reportPlaybackState(true);
          }, true);
          document.addEventListener('ended', () => {
            clearSeekResumeTimer();
            seekResumePendingUntil = 0;
            if (!window.__tubeliteSettings || !window.__tubeliteSettings.loopVideo) {
              userPausedWatchKey = '';
              window.__tlUserPausedWatchKey = '';
              window.__tlPipUserPaused = false;
              kickstartAttempts = 0;
            }
            handleVideoAdsFast();
            reportPlaybackState(true);
          }, true);

          // Prevent YouTube mobile web from auto-pausing playback during Mini-Player or Android PiP transitions
          if (!window.__tubeliteDocStartInstalled) {
            try {
              const origHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');
              const origWebkitHiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitHidden');
              const origVisDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');
              const origWebkitVisDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'webkitVisibilityState');
              const origHasFocus = document.hasFocus;
              const keepVis = () => !!(window.__tlWatchMiniActive || window.__tlPipActive);
              Object.defineProperty(document, 'hidden', {
                configurable: true,
                get: function() {
                  if (keepVis()) return false;
                  return origHiddenDesc && origHiddenDesc.get ? origHiddenDesc.get.call(document) : false;
                }
              });
              Object.defineProperty(document, 'webkitHidden', {
                configurable: true,
                get: function() {
                  if (keepVis()) return false;
                  return origWebkitHiddenDesc && origWebkitHiddenDesc.get ? origWebkitHiddenDesc.get.call(document) : false;
                }
              });
              Object.defineProperty(document, 'visibilityState', {
                configurable: true,
                get: function() {
                  if (keepVis()) return 'visible';
                  return origVisDesc && origVisDesc.get ? origVisDesc.get.call(document) : 'visible';
                }
              });
              Object.defineProperty(document, 'webkitVisibilityState', {
                configurable: true,
                get: function() {
                  if (keepVis()) return 'visible';
                  return origWebkitVisDesc && origWebkitVisDesc.get ? origWebkitVisDesc.get.call(document) : 'visible';
                }
              });
              Object.defineProperty(document, 'hasFocus', {
                configurable: true,
                value: function() {
                  if (keepVis()) return true;
                  return typeof origHasFocus === 'function' ? origHasFocus.call(document) : true;
                }
              });
            } catch (_) {}
            const blockPipHideEvent = (e) => {
              if (window.__tlWatchMiniActive || window.__tlPipActive) {
                e.stopImmediatePropagation();
              }
            };
            document.addEventListener('visibilitychange', blockPipHideEvent, true);
            document.addEventListener('webkitvisibilitychange', blockPipHideEvent, true);
            document.addEventListener('freeze', blockPipHideEvent, true);
            window.addEventListener('pagehide', blockPipHideEvent, true);
            window.addEventListener('blur', blockPipHideEvent, true);
            window.addEventListener('focusout', blockPipHideEvent, true);
          }

          window.__tubeliteProtectPlayback = function(durationMs) {
            const ms = Number(durationMs) || 8500;
            const until = Date.now() + ms;
            if (until > (window.__tlProtectPlaybackUntil || 0)) {
              window.__tlProtectPlaybackUntil = until;
            }
            userPausedWatchKey = '';
            window.__tlUserPausedWatchKey = '';
            window.__tlPipUserPaused = false;
            lastExplicitPauseBtnAt = 0;
            window.__tlExplicitPauseBtnAt = 0;
            try {
              const { player, video } = getActivePlayerAndVideo();
              if (video && video.paused && !video.ended && !isActiveAdState(player)) {
                playVideoSafely(player, video);
              }
            } catch (_) {}
          };

          function isExactSubscribeAction(label) {
            if (!label || label.length > 48) return false;
            return label === 'subscribe' ||
              label === 'subscribed' ||
              label.startsWith('subscribe ') ||
              label.startsWith('subscribed ') ||
              label.startsWith('subscribe to ') ||
              label.startsWith('unsubscribe from ') ||
              label === 'सब्सक्राइब' ||
              label === 'सब्सक्राइब किया';
          }

          function getChannelContextFromPage(trigger) {
            const p = location.pathname || '';
            const isChannelPage = p.startsWith('/@') || p.startsWith('/channel/') || p.startsWith('/c/') || p.startsWith('/user/');

            let name = '';
            let url = '';
            let avatar = '';

            // 1. Check card / owner container around the clicked Subscribe button
            const ownerScope = trigger && trigger.closest ? trigger.closest(
              'ytm-slim-owner-renderer, ytm-video-owner-renderer, ytm-c4-tabbed-header-renderer, yt-page-header-view-model, ytm-channel-renderer, ytm-reel-player-header-renderer, ytm-reel-channel-bar-renderer, reel-player-header-renderer, ytm-reel-video-renderer'
            ) : null;

            const nameSelectors = [
              '.slim-owner-channel-name',
              'ytm-slim-owner-renderer .yt-core-attributed-string',
              'ytm-slim-owner-renderer a[href*="/@"]',
              'ytm-slim-owner-renderer a[href*="/channel/"]',
              'ytm-video-owner-renderer .yt-core-attributed-string',
              'ytm-reel-channel-bar-renderer a',
              'ytm-reel-player-header-renderer a',
              'reel-player-header-renderer a',
              '.subhead .yt-core-attributed-string',
              '.ytm-channel-name',
              'h1.dynamic-text-view-model-wiz__h1',
              'ytm-c4-tabbed-header-renderer .title',
              '.c4-tabbed-header-title',
              'yt-page-header-view-model h1'
            ];
            for (const sel of nameSelectors) {
              const el = (ownerScope && ownerScope.querySelector(sel)) || document.querySelector(sel);
              if (el) {
                const raw = (el.textContent || el.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                const cleaned = raw.replace(/\s*-\s*YouTube\s*$/i, '').trim();
                if (cleaned && !/^(subscribe|subscribed)$/i.test(cleaned) && !/^\d[\d.,kmb\s]*subscribers?$/i.test(cleaned)) {
                  name = cleaned;
                  break;
                }
              }
            }

            if (!name) {
              try {
                const mp = document.querySelector('#movie_player');
                if (mp && typeof mp.getVideoData === 'function') {
                  const vd = mp.getVideoData();
                  if (vd && vd.author && String(vd.author).trim()) {
                    name = String(vd.author).trim();
                  }
                }
              } catch (_) {}
            }

            if (isChannelPage) {
              url = location.origin + p;
              if (!name) {
                const ogTitle = document.querySelector('meta[property="og:title"]');
                const ogVal = ogTitle ? (ogTitle.getAttribute('content') || '').replace(/\s*-\s*YouTube\s*$/i, '').trim() : '';
                if (ogVal && ogVal.toLowerCase() !== 'youtube') name = ogVal;
              }
            } else {
              const linkSelectors = [
                'a[href^="/@"]',
                'a[href*="/@"]',
                'a[href^="/channel/"]',
                'a[href*="/channel/"]',
                'a[href^="/c/"]',
                'a[href^="/user/"]'
              ];
              for (const sel of linkSelectors) {
                const a = (ownerScope && ownerScope.querySelector(sel)) ||
                  document.querySelector('ytm-slim-owner-renderer ' + sel) ||
                  document.querySelector(sel);
                if (a) {
                  const href = a.getAttribute('href') || '';
                  if (href) {
                    url = href.startsWith('http') ? href : (location.origin + href);
                    if (!name) {
                      const txt = (a.textContent || a.getAttribute('aria-label') || '').replace(/\s+/g, ' ').trim();
                      if (txt && !/^(subscribe|subscribed)$/i.test(txt)) name = txt;
                    }
                    break;
                  }
                }
              }
            }

            if (!name && url) {
              try {
                const u = new URL(url, location.origin);
                const segs = (u.pathname || '').split('/').filter(Boolean);
                if (segs.length > 0 && segs[0].startsWith('@')) {
                  name = segs[0];
                }
              } catch (_) {}
            }

            const imgSelectors = [
              'ytm-profile-icon img',
              '.profile-icon-img',
              'img[src*="yt3.ggpht.com"]',
              'img[src*="yt3.googleusercontent.com"]',
              'meta[property="og:image"]'
            ];
            for (const sel of imgSelectors) {
              const img = (ownerScope && ownerScope.querySelector(sel)) || document.querySelector(sel);
              if (img) {
                const src = img.tagName === 'META' ? (img.getAttribute('content') || '') : (img.getAttribute('src') || img.currentSrc || '');
                if (src && src.startsWith('http')) { avatar = src; break; }
              }
            }

            return { name: name || '', url: url, avatar: avatar };
          }

          function computeLocalChannelKey(name, url) {
            if (url) {
              try {
                const u = new URL(url, location.origin);
                const path = (u.pathname || '').replace(/\/+$/, '').toLowerCase();
                if (path.startsWith('/@') || path.startsWith('/channel/') || path.startsWith('/c/') || path.startsWith('/user/')) {
                  return path;
                }
              } catch (_) {}
            }
            const slug = (name || '').trim().toLowerCase().replace(/[^a-z0-9\u0900-\u097f]+/g, '_').replace(/^_+|_+$/g, '');
            return slug ? ('name:' + slug) : '';
          }

          window.__tubeliteSyncSubscribeButtons = function() {
            const p = location.pathname || '';
            if (p === '/' || p.startsWith('/results')) return;
            const keys = Array.isArray(window.__tubeliteSubscribedKeys) ? window.__tubeliteSubscribedKeys : [];
            const keySet = new Set(keys);
            const btns = queryAllDeep(
              document,
              'ytm-subscribe-button-renderer button, yt-subscribe-button-view-model button, subscribe-button-view-model button, button[aria-label*="Subscribe" i], button[aria-label*="Subscribed" i]',
              false
            );
            for (let i = 0; i < btns.length; i++) {
              const btn = btns[i];
              const aria = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '')).toLowerCase().trim();
              const txt = getCleanButtonText(btn);
              if (!isExactSubscribeAction(txt) && !isExactSubscribeAction(aria)) continue;
              const ctx = getChannelContextFromPage(btn);
              const k = computeLocalChannelKey(ctx.name, ctx.url);
              if (!k) continue;
              const isSub = keySet.has(k);
              const desiredLabel = isSub ? 'Subscribed' : 'Subscribe';
              btn.setAttribute('data-tl-subscribed', isSub ? 'true' : 'false');
              btn.setAttribute('aria-label', desiredLabel);
              const textNodes = btn.querySelectorAll('.yt-spec-button-shape-next__button-text-content, span.yt-core-attributed-string, span');
              let updatedSpan = false;
              for (let j = 0; j < textNodes.length; j++) {
                const sp = textNodes[j];
                if (sp.children && sp.children.length > 0) continue;
                if ((sp.textContent || '').trim().length > 0) {
                  if (sp.textContent !== desiredLabel) sp.textContent = desiredLabel;
                  updatedSpan = true;
                  break;
                }
              }
              if (!updatedSpan) {
                const fallbackSpan = btn.querySelector('.yt-spec-button-shape-next__button-text-content, span.yt-core-attributed-string, span');
                if (fallbackSpan && !fallbackSpan.querySelector('svg')) {
                  fallbackSpan.textContent = desiredLabel;
                }
              }
              if (isSub) {
                btn.style.setProperty('opacity', '0.88', 'important');
              } else {
                btn.style.removeProperty('opacity');
              }
            }
          };

          function isExplicitPlayPauseButton(target, path) {
            const nodesToCheck = [];
            if (Array.isArray(path) && path.length > 0) {
              for (let i = 0; i < path.length; i++) {
                const n = path[i];
                if (n && n.nodeType === 1) nodesToCheck.push(n);
              }
            } else if (target && target.nodeType === 1) {
              nodesToCheck.push(target);
            }
            for (let i = 0; i < nodesToCheck.length; i++) {
              const el = nodesToCheck[i];
              if (el.matches && el.matches('.ytp-large-play-button, .ytp-play-button, .player-control-play-pause-icon, .icon-button.player-control-play-pause-icon, .reel-player-play-button')) {
                return true;
              }
              if (el.closest && el.closest('.ytp-large-play-button, .ytp-play-button, .player-control-play-pause-icon, .icon-button.player-control-play-pause-icon, .reel-player-play-button')) {
                return true;
              }
              const tag = (el.tagName || '').toUpperCase();
              const role = el.getAttribute ? (el.getAttribute('role') || '').toLowerCase() : '';
              if (tag === 'BUTTON' || role === 'button') {
                const aria = ((el.getAttribute('aria-label') || '') + ' ' + (el.getAttribute('title') || ''))
                  .replace(/\s+/g, ' ').trim().toLowerCase();
                if (aria && !aria.includes('autoplay') && !aria.includes('playlist') && !aria.includes('playback')) {
                  if (/^(play|pause|resume)(\s+video)?$/.test(aria)) {
                    return true;
                  }
                }
                const cls = (typeof el.className === 'string' ? el.className : '').toLowerCase();
                if (cls.includes('play-pause')) return true;
              }
            }
            return false;
          }

          function isShortsVideoTapSurface(target, path) {
            if (!isShortsRoute()) return false;
            const inReel = findInPathOrClosest(
              target,
              path,
              'ytm-reel-video-renderer, ytm-reel-player-overlay-renderer, reel-player-overlay-view-model, ytm-shorts-page, shorts-page, ytm-shorts, #shorts-container, .shorts-container, #shorts-player, ytm-shorts-player, yt-shorts-player-controls, shorts-video-view-model, yt-shorts-video-view-model, shorts-player-overlay-view-model, ytm-player, .reel-video-in-sequence, .reel-video-in-sequence-new, .html5-video-player, video'
            );
            if (!inReel) return false;
            const nonPlayControl = findInPathOrClosest(
              target,
              path,
              'a[href], ytm-like-button-renderer, ytm-dislike-button-renderer, ytm-comment-button-renderer, ytm-share-button-renderer, ytm-subscribe-button-renderer, ytm-pivot-button-renderer, ytm-menu-renderer, ytm-progress-bar, .ytm-progress-bar, [role="slider"], [aria-label*="like" i], [aria-label*="comment" i], [aria-label*="share" i], [aria-label*="subscribe" i], [aria-label*="more" i], [aria-label*="menu" i], [aria-label*="remix" i], [aria-label*="sound" i], [aria-label*="caption" i], [aria-label*="mute" i], input, textarea'
            );
            if (nonPlayControl) return false;
            const btn = findInPathOrClosest(target, path, 'button, [role="button"]');
            if (btn) {
              // Check ONLY aria-label/title (never btn.textContent, which includes Short title/channel text inside overlay tap wrappers)
              const aria = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '')).trim().toLowerCase();
              const isExplicitPlayWord = aria.includes('play') || aria.includes('pause') || aria.includes('resume') || aria.includes('tap') || aria.includes('video') || aria.includes('short');
              if (!isExplicitPlayWord) {
                const blockedAction = /\b(like|dislike|comment|share|subscribe|remix|sound|audio|music|mute|unmute|volume|caption|subtitle|menu|more|close|back|search|channel|description|next|previous|fullscreen|settings|save|download|pivot|shop|product)\b/.test(aria);
                if (blockedAction) return false;
                const r = btn.getBoundingClientRect ? btn.getBoundingClientRect() : null;
                const isLargeTapSurface = !!(r && r.width >= 120 && r.height >= 120);
                if (aria && !isLargeTapSurface) {
                  return false;
                }
              }
            }
            return true;
          }

          function findInPathOrClosest(target, path, selector) {
            if (Array.isArray(path) && path.length > 0) {
              for (let i = 0; i < path.length; i++) {
                const n = path[i];
                if (n && n.nodeType === 1 && n.matches && n.matches(selector)) {
                  return n;
                }
              }
            }
            return (target && target.closest) ? target.closest(selector) : null;
          }

          let menuCheckTimers = [];
          function scheduleMenuStateChecks() {
            for (let i = 0; i < menuCheckTimers.length; i++) {
              clearTimeout(menuCheckTimers[i]);
            }
            menuCheckTimers = [];
            reportVideoMenuState();
            [25, 110, 280, 650].forEach(ms => {
              menuCheckTimers.push(setTimeout(reportVideoMenuState, ms));
            });
          }

          function handleMenuSurfaceTouchHint(e) {
            if (!isDedicatedWatchPage()) return false;
            const path = typeof e.composedPath === 'function' ? e.composedPath() : [];
            const target = (path && path.length > 0 ? path[0] : e.target);
            if (!target || target.nodeType !== 1) return false;
            for (let i = 0; i < path.length; i++) {
              const pNode = path[i];
              if (!pNode || pNode.nodeType !== 1) continue;
              if (isElementInsideMenuSurface(pNode)) {
                menuSurfaceInteractionAt = Date.now();
                reportVideoMenuState(true);
                return true;
              }
              const pId = (pNode.id || '').toLowerCase();
              const pTag = (pNode.tagName || '').toLowerCase();
              if (pId === 'movie_player' || pId === 'player-container-id' || pId === 'shorts-player' ||
                  pTag === 'ytm-shorts-player' || pTag === 'ytm-reel-video-renderer' ||
                  pTag === 'ytm-shorts-page' || pTag === 'shorts-page' || pTag === 'ytm-shorts' ||
                  pTag === 'ytm-watch' || pTag === 'ytm-app') {
                break;
              }
            }
            if (isElementInsideMenuSurface(target)) {
              menuSurfaceInteractionAt = Date.now();
              reportVideoMenuState(true);
              return true;
            }
            scheduleMenuStateChecks();
            return false;
          }

          const PLAYER_AND_SHORTS_CONTAINER_SELECTOR = '#movie_player, .html5-video-player, #player-container-id, .player-container, ytm-custom-control, .player-controls-overlay, yt-player-controls-overlay, ytm-player-controls-overlay, #player-control-overlay, #player-control-container, ytm-reel-video-renderer, ytm-reel-player-overlay-renderer, reel-player-overlay-view-model, ytm-shorts-page, shorts-page, ytm-shorts, #shorts-container, .shorts-container, #shorts-player, ytm-shorts-player, yt-shorts-player-controls, shorts-video-view-model, yt-shorts-video-view-model, shorts-player-overlay-view-model, ytm-player, .reel-video-in-sequence, .reel-video-in-sequence-new';
          const SCRUB_SELECTOR = '.ytp-progress-bar-container, .ytp-progress-bar, .ytp-progress-bar-padding, ytm-progress-bar, .ytm-progress-bar, .ytm-progress-bar-line, .progress-bar-line, .ytProgressBarHost, .ytProgressBarLineProgressBarLine, .ytProgressBarPlayheadHost, .ytProgressBarPlayheadProgressBarPlayheadDot, .ytp-scrubber-container, .ytp-scrubber-button, [role="slider"], [class*="progress-bar" i], [class*="ProgressBar" i], [class*="scrubber" i], [class*="playhead" i], .player-controls-bottom, .ytp-chrome-bottom';
          let pendingPlayerTapIntent = null;

          function capturePlayerTapIntent(target, path) {
            if (!isDedicatedWatchPage()) return;
            const now = Date.now();
            if (pendingPlayerTapIntent && (now - pendingPlayerTapIntent.at) < 450 && pendingPlayerTapIntent.href === location.href) {
              return;
            }
            const explicitBtn = isExplicitPlayPauseButton(target, path);
            const shortsTap = isShortsVideoTapSurface(target, path);
            if (!explicitBtn && !shortsTap) return;
            const { video } = getActivePlayerAndVideo();
            if (!video || video.ended) return;
            const wasPaused = !!video.paused;
            pendingPlayerTapIntent = {
              wasPaused: wasPaused,
              wantResume: wasPaused,
              href: location.href,
              isShorts: shortsTap,
              at: now
            };
            if (wasPaused) {
              lastExplicitPauseBtnAt = 0;
              lastNonSeekPauseSetAt = 0;
              seekResumePendingUntil = 0;
              window.__tlExplicitPlayTapAt = now;
              userPausedWatchKey = '';
              window.__tlUserPausedWatchKey = '';
              window.__tlPipUserPaused = false;
              clearSeekResumeTimer();
            }
          }

          function isSliderTouchTarget(target, path, clientY) {
            if (findInPathOrClosest(target, path, SCRUB_SELECTOR)) return true;
            if (Number.isFinite(clientY) && isDedicatedWatchPage() && !isShortsRoute()) {
              const box = document.querySelector('#movie_player, .html5-video-player, #player-container-id, ytm-player');
              if (box && typeof box.getBoundingClientRect === 'function') {
                const r = box.getBoundingClientRect();
                if (r.height > 40 && clientY >= (r.top + r.height * 0.58) && clientY <= (r.bottom + 14)) {
                  return true;
                }
              }
            }
            return false;
          }
          function updateScrubberTouchLock(active) {
            if (scrubberTouchActive === active) return;
            scrubberTouchActive = active;
            if (active) {
              window.__tlSeekGen = (window.__tlSeekGen || 0) + 1;
              window.__tlLastUserSeekAt = Date.now();
            }
            if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setScrubberTouchActive === 'function') {
              window.TubeLiteBridge.setScrubberTouchActive(active);
            }
          }

          let barScrubState = null;
          let suppressBarClickUntil = 0;
          let scrubHudEl = null;
          let scrubHudParts = null;

          function formatScrubSeconds(totalSec) {
            const s = Math.max(0, Math.floor(totalSec || 0));
            const h = Math.floor(s / 3600);
            const m = Math.floor((s % 3600) / 60);
            const sec = s % 60;
            const pad = (n) => (n < 10 ? '0' + n : String(n));
            return h > 0 ? (h + ':' + pad(m) + ':' + pad(sec)) : (m + ':' + pad(sec));
          }

          function findFullProgressBarHost(target, path, clientX, clientY) {
            if (!isDedicatedWatchPage() || isShortsRoute()) return null;
            const explicitSliderPart = findInPathOrClosest(
              target,
              path,
              '[role="slider"], .ytProgressBarPlayheadHost, .ytProgressBarPlayheadProgressBarPlayheadDot, .ytp-scrubber-container, .ytp-scrubber-button'
            );
            if (!explicitSliderPart &&
                findInPathOrClosest(target, path, 'button, a[href], ytm-menu-renderer, [aria-label*="Settings" i], [aria-label*="Caption" i], [aria-label*="Fullscreen" i], [aria-label*="Minimize" i], .player-control-play-pause-icon')) {
              return null;
            }
            const strictBarSel = '.ytProgressBarHost, ytm-progress-bar, yt-progress-bar, .ytp-progress-bar-container, .ytp-progress-bar, .ytm-progress-bar, .ytm-progress-bar-line, .progress-bar-line, [role="slider"]';
            let barHost = findInPathOrClosest(target, path, strictBarSel);
            const barCandidateSel = '.ytProgressBarHost, ytm-progress-bar, yt-progress-bar, .ytp-progress-bar-container, .ytp-progress-bar, .ytm-progress-bar-line, [role="slider"]';
            if (!barHost && Number.isFinite(clientY)) {
              const candidates = queryAllDeep(document, barCandidateSel, false);
              let bestScore = -1;
              for (let i = 0; i < candidates.length; i++) {
                const c = candidates[i];
                if (!c || !c.isConnected) continue;
                const r = c.getBoundingClientRect();
                const dist = Math.abs(clientY - (r.top + r.height * 0.5));
                if (r.width >= 80 && dist <= 44 && clientX >= (r.left - 24) && clientX <= (r.right + 24)) {
                  const score = r.width - dist * 2;
                  if (score > bestScore) {
                    bestScore = score;
                    barHost = c;
                  }
                }
              }
            }
            if (!barHost) return null;
            let best = barHost;
            let bestRect = best.getBoundingClientRect();
            let curr = best.parentElement || (best.getRootNode && best.getRootNode().host) || null;
            for (let step = 0; step < 12 && curr && curr !== document.body; step++) {
              if (curr.matches && curr.matches('.ytProgressBarHost, ytm-progress-bar, yt-progress-bar, .ytp-progress-bar-container, .ytp-progress-bar, .ytm-progress-bar, .ytm-progress-bar-line')) {
                const r = curr.getBoundingClientRect();
                if (r.width >= Math.max(80, bestRect.width) && r.height <= 110) {
                  best = curr;
                  bestRect = r;
                }
              }
              curr = curr.parentElement || (curr.getRootNode && curr.getRootNode().host) || null;
            }
            if ((bestRect.width < 80 || bestRect.width < (window.innerWidth * 0.35)) && Number.isFinite(clientY)) {
              const candidates = queryAllDeep(document, barCandidateSel, false);
              for (let i = 0; i < candidates.length; i++) {
                const c = candidates[i];
                if (!c || !c.isConnected) continue;
                const r = c.getBoundingClientRect();
                const dist = Math.abs(clientY - (r.top + r.height * 0.5));
                if (r.width > bestRect.width && r.width >= 80 && r.height <= 110 && dist <= 44) {
                  best = c;
                  bestRect = r;
                }
              }
            }
            return bestRect.width >= 80 ? { el: best, rect: bestRect } : null;
          }

          function ensureOnlineScrubHudParts() {
            const hostParent = document.fullscreenElement || document.body || root;
            if (!scrubHudEl || !scrubHudEl.isConnected) {
              // Trusted-Types-safe DOM creation (never assign innerHTML on m.youtube.com!).
              scrubHudEl = document.createElement('div');
              scrubHudEl.id = 'tubelite-scrub-hud';
              scrubHudEl.style.cssText = 'position:fixed;z-index:2147483645;pointer-events:none;left:0;top:0;width:0;height:0;display:none;';

              const track = document.createElement('div');
              track.setAttribute('data-tl-hud-track', '1');
              track.style.cssText = 'position:absolute;left:0;right:0;height:5px;border-radius:999px;background:rgba(255,255,255,0.32);overflow:visible;';

              const fill = document.createElement('div');
              fill.setAttribute('data-tl-hud-fill', '1');
              fill.style.cssText = 'height:100%;width:0%;border-radius:999px;background:linear-gradient(90deg,#0D6EFD 0%,#389BFF 100%);';

              const dot = document.createElement('div');
              dot.setAttribute('data-tl-hud-dot', '1');
              dot.style.cssText = 'position:absolute;top:50%;width:18px;height:18px;margin-top:-9px;margin-left:-9px;border-radius:50%;background:#389BFF;border:2.5px solid #FFFFFF;box-shadow:0 1px 6px rgba(0,0,0,0.55);';

              const pill = document.createElement('div');
              pill.setAttribute('data-tl-hud-pill', '1');
              pill.style.cssText = 'position:absolute;transform:translateX(-50%);padding:4px 10px;border-radius:999px;background:rgba(14,21,32,0.92);color:#EBF2FA;border:1px solid rgba(56,155,255,0.5);font-size:12px;font-weight:600;white-space:nowrap;box-shadow:0 2px 8px rgba(0,0,0,0.38);';

              track.appendChild(fill);
              track.appendChild(dot);
              scrubHudEl.appendChild(track);
              scrubHudEl.appendChild(pill);
              scrubHudParts = { fill: fill, dot: dot, pill: pill };
              hostParent.appendChild(scrubHudEl);
            } else if (scrubHudEl.parentNode !== hostParent) {
              hostParent.appendChild(scrubHudEl);
            }
            return scrubHudParts;
          }

          function renderOnlineScrubHud(rect, ratio, targetSec, durSec) {
            if (!rect || rect.width < 40) return;
            const parts = ensureOnlineScrubHudParts();
            if (!parts) return;
            const clampedRatio = Math.max(0, Math.min(1, ratio));
            const pct = clampedRatio * 100;
            const cy = rect.top + rect.height * 0.5;
            scrubHudEl.style.display = 'block';
            scrubHudEl.style.left = rect.left + 'px';
            scrubHudEl.style.top = (cy - 2.5) + 'px';
            scrubHudEl.style.width = rect.width + 'px';
            scrubHudEl.style.height = '5px';
            parts.fill.style.width = pct.toFixed(3) + '%';
            parts.dot.style.left = pct.toFixed(3) + '%';
            parts.pill.style.left = Math.max(46, Math.min(rect.width - 46, rect.width * clampedRatio)) + 'px';
            parts.pill.style.top = '-40px';
            parts.pill.textContent = formatScrubSeconds(targetSec) + ' / ' + formatScrubSeconds(durSec);
          }

          function hideOnlineScrubHud() {
            if (scrubHudEl) {
              scrubHudEl.style.display = 'none';
            }
          }

          function syncNativeBarVisualRatio(barEl, ratio) {
            try {
              const scope = barEl || document;
              const pct = Math.max(0, Math.min(100, ratio * 100)).toFixed(2) + '%';
              const playedNodes = queryAllDeep(
                scope,
                '.ytProgressBarLineProgressBarPlayed, .ytm-progress-bar-played, .progress-bar-played, .ytp-play-progress',
                false
              );
              for (let i = 0; i < playedNodes.length; i++) {
                const n = playedNodes[i];
                if (n && n.style) {
                  n.style.width = pct;
                  n.style.transform = '';
                }
              }
              const headNodes = queryAllDeep(
                scope,
                '.ytProgressBarPlayheadHost, .ytm-progress-bar-playhead, .ytp-scrubber-container',
                false
              );
              for (let i = 0; i < headNodes.length; i++) {
                const n = headNodes[i];
                if (n && n.style) {
                  n.style.left = pct;
                }
              }
            } catch (_) {}
          }

          document.addEventListener('touchstart', (e) => {
            try {
              const path = typeof e.composedPath === 'function' ? e.composedPath() : [];
              const target = (path && path.length > 0 ? path[0] : e.target);
              const inMenuSurface = handleMenuSurfaceTouchHint(e);
              if (inMenuSurface) {
                updateScrubberTouchLock(true);
              } else {
                const t0 = e.touches && e.touches[0];
                const ty = t0 ? t0.clientY : NaN;
                const tx = t0 ? t0.clientX : NaN;
                if (e.touches && e.touches.length === 1 && !adWasShowing) {
                  const barInfo = findFullProgressBarHost(target, path, tx, ty);
                  if (barInfo) {
                    const { player, video } = getActivePlayerAndVideo();
                    let dur = (player && typeof player.getDuration === 'function') ? Number(player.getDuration()) : 0;
                    if (!(dur > 1) && video && Number.isFinite(video.duration)) dur = video.duration;
                    if (dur > 1 && video) {
                      if (scrubCommitHideTimer) {
                        clearTimeout(scrubCommitHideTimer);
                        scrubCommitHideTimer = null;
                      }
                      scrubCommitHold = null;
                      pendingPlayerTapIntent = null;
                      const ratio = Math.max(0, Math.min(1, (tx - barInfo.rect.left) / barInfo.rect.width));
                      const safeMax = dur > 3 ? (dur - 0.8) : (dur * 0.96);
                      const initialTarget = Math.max(0, Math.min(safeMax, ratio * dur));
                      barScrubState = {
                        barEl: barInfo.el,
                        rect: barInfo.rect,
                        dur: dur,
                        safeMax: safeMax,
                        ratio: ratio,
                        target: initialTarget,
                        wasPlaying: !video.paused && !video.ended
                      };
                      root.setAttribute('data-tubelite-native-scrub', 'true');
                      updateScrubberTouchLock(true);
                      window.__tlLastUserSeekAt = Date.now();
                      renderOnlineScrubHud(barInfo.rect, ratio, initialTarget, dur);
                      syncNativeBarVisualRatio(barInfo.el, ratio);
                      e.preventDefault();
                      e.stopPropagation();
                      e.stopImmediatePropagation();
                      return;
                    }
                  }
                }
                if (isSliderTouchTarget(target, path, ty)) {
                  updateScrubberTouchLock(true);
                }
                if (findInPathOrClosest(target, path, PLAYER_AND_SHORTS_CONTAINER_SELECTOR)) {
                  window.__tlLastPlayerTouchAt = Date.now();
                  if (e.isTrusted === true) {
                    capturePlayerTapIntent(target, path);
                  }
                }
              }
            } catch (_) {}
          }, { capture: true, passive: false });

          document.addEventListener('touchmove', (e) => {
            if (!barScrubState) return;
            try {
              if (!e.touches || e.touches.length !== 1) return;
              const touch = e.touches[0];
              const rect = barScrubState.rect;
              // Direct 1:1 absolute finger-X tracking so scrubber dot stays glued beneath the finger
              const ratio = Math.max(0, Math.min(1, (touch.clientX - rect.left) / rect.width));
              barScrubState.ratio = ratio;
              barScrubState.target = Math.max(0, Math.min(barScrubState.safeMax, ratio * barScrubState.dur));
              window.__tlLastUserSeekAt = Date.now();
              renderOnlineScrubHud(rect, ratio, barScrubState.target, barScrubState.dur);
              syncNativeBarVisualRatio(barScrubState.barEl, ratio);
              e.preventDefault();
              e.stopPropagation();
              e.stopImmediatePropagation();
            } catch (_) {}
          }, { capture: true, passive: false });

          function captureOverflowCardContextIfApplicable(trigger, path) {
            if (!trigger) return false;
            const aria = ((trigger.getAttribute('aria-label') || '') + ' ' + (trigger.getAttribute('title') || '')).toLowerCase().trim();
            const cls = (typeof trigger.className === 'string' ? trigger.className : '').toLowerCase();
            const inMenuRenderer = !!findInPathOrClosest(trigger, path, 'ytm-menu-renderer, .media-item-menu, .lockup-attachments-renderer');
            const hasThreeDotSvg = (() => {
              const svg = trigger.querySelector ? trigger.querySelector('svg') : null;
              if (!svg) return false;
              if (svg.querySelectorAll('circle').length >= 3) return true;
              const paths = svg.querySelectorAll('path');
              for (let i = 0; i < paths.length; i++) {
                const d = (paths[i].getAttribute('d') || '').toLowerCase();
                if (d.includes('m12 16.5') || d.includes('m12 8') || d.includes('m12 10') || d.includes('m12 3') ||
                    d.includes('m12 17') || d.includes('m6 12') || d.includes('m12 15') || d.includes('m12 5')) {
                  return true;
                }
              }
              return false;
            })();
            const hasPopup = (trigger.getAttribute('aria-haspopup') || '').toLowerCase() === 'true' ||
              (trigger.getAttribute('aria-haspopup') || '').toLowerCase() === 'menu';
            const looksLikeOverflow =
              inMenuRenderer ||
              hasThreeDotSvg ||
              hasPopup ||
              aria.includes('more') ||
              aria.includes('action') ||
              aria.includes('menu') ||
              aria.includes('option') ||
              aria.includes('setting') ||
              cls.includes('overflow') ||
              cls.includes('menu-button');
            if (!looksLikeOverflow) return false;

            lastOverflowTapAt = Date.now();
            const cardEl = findInPathOrClosest(trigger, path, NI_CARD_SELECTOR);
            if (cardEl &&
                !findInPathOrClosest(trigger, path, '#movie_player, ytm-custom-control, ytm-slim-video-action-bar-renderer, .slim-video-action-bar-actions, ytm-slim-video-metadata-section-renderer')) {
              const meta = extractCardMetadata(cardEl);
              if (meta && (meta.videoId || meta.title)) {
                lastOverflowCardContext = {
                  card: meta.card,
                  videoId: meta.videoId,
                  url: meta.url,
                  title: meta.title,
                  channelName: meta.channelName,
                  channelUrl: meta.channelUrl,
                  capturedAt: Date.now()
                };
              } else {
                lastOverflowCardContext = null;
              }
            } else {
              lastOverflowCardContext = null;
            }
            return true;
          }

          document.addEventListener('pointerdown', (e) => {
            if (barScrubState) {
              e.stopPropagation();
              e.stopImmediatePropagation();
              return;
            }
            const path = typeof e.composedPath === 'function' ? e.composedPath() : [];
            const target = (path && path.length > 0 ? path[0] : e.target);
            if (!target || target.nodeType !== 1) return;
            const inMenuSurface = handleMenuSurfaceTouchHint(e);
            if (inMenuSurface) {
              updateScrubberTouchLock(true);
              return;
            }
            if (e.isPrimary !== false && !adWasShowing && isDedicatedWatchPage() && !isShortsRoute()) {
              const hitBar = findFullProgressBarHost(target, path, e.clientX, e.clientY);
              if (hitBar) {
                pointerBarBlockUntil = Date.now() + 900;
                updateScrubberTouchLock(true);
                e.stopPropagation();
                e.stopImmediatePropagation();
                return;
              }
            }
            const overflowTrigger = findInPathOrClosest(target, path, 'button, ytm-menu-renderer button, yt-icon-button, [role="button"]');
            if (overflowTrigger && !overflowTrigger.closest('#movie_player, ytm-custom-control')) {
              captureOverflowCardContextIfApplicable(overflowTrigger, path);
            }
            if (isSliderTouchTarget(target, path, e.clientY)) {
              updateScrubberTouchLock(true);
            }
            if (findInPathOrClosest(target, path, PLAYER_AND_SHORTS_CONTAINER_SELECTOR)) {
              window.__tlLastPlayerTouchAt = Date.now();
              if (e.isTrusted === true && isDedicatedWatchPage()) {
                capturePlayerTapIntent(target, path);
                const { video } = getActivePlayerAndVideo();
                if (isExplicitPlayPauseButton(target, path) || isShortsVideoTapSurface(target, path)) {
                  const wantResume = pendingPlayerTapIntent ? pendingPlayerTapIntent.wantResume : !!(video && video.paused);
                  if (wantResume) {
                    window.__tlExplicitPlayTapAt = Date.now();
                    window.__tlExplicitPauseBtnAt = 0;
                    userPausedWatchKey = '';
                    window.__tlUserPausedWatchKey = '';
                    window.__tlPipUserPaused = false;
                  } else if (video && !video.paused) {
                    const pNow = Date.now();
                    lastExplicitPauseBtnAt = pNow;
                    window.__tlExplicitPauseBtnAt = pNow;
                  }
                }
              }
            }
          }, true);

          document.addEventListener('pointermove', (e) => {
            if (barScrubState || Date.now() < pointerBarBlockUntil || Date.now() < suppressBarClickUntil) {
              e.stopPropagation();
              e.stopImmediatePropagation();
            }
          }, true);

          function commitBarScrub(cancelled) {
            if (!barScrubState) return;
            const st = barScrubState;
            barScrubState = null;
            pointerBarBlockUntil = 0;
            pendingPlayerTapIntent = null;
            root.removeAttribute('data-tubelite-native-scrub');
            suppressBarClickUntil = Date.now() + 420;
            if (scrubCommitHideTimer) {
              clearTimeout(scrubCommitHideTimer);
              scrubCommitHideTimer = null;
            }
            if (cancelled) {
              scrubCommitHold = null;
              hideOnlineScrubHud();
              return;
            }
            const now = Date.now();
            lastMediaSeekAt = now;
            window.__tlLastUserSeekAt = now;
            ignoreStaleProgressUntil = now + 850;
            const { player, video } = getActivePlayerAndVideo();
            let target = Math.max(0, st.target);
            const dur = st.dur;
            if (dur > 3) target = Math.min(dur - 0.8, target);
            else if (dur > 1) target = Math.min(dur * 0.96, target);
            renderOnlineScrubHud(st.rect, st.ratio, target, dur);
            syncNativeBarVisualRatio(st.barEl, st.ratio);
            scrubCommitHold = { target: target, until: now + 700 };
            scrubCommitHideTimer = setTimeout(() => {
              scrubCommitHideTimer = null;
              scrubCommitHold = null;
              if (!barScrubState) hideOnlineScrubHud();
            }, 700);
            try {
              if (player && typeof player.seekTo === 'function') {
                player.seekTo(target, true);
              } else if (video) {
                video.currentTime = target;
              }
              if (st.wasPlaying && video && !video.ended) {
                seekResumePendingUntil = now + 5000;
                scheduleCleanSeekResume(110);
              }
              if (window.TubeLiteBridge && typeof window.TubeLiteBridge.reportPlaybackProgress === 'function') {
                window.TubeLiteBridge.reportPlaybackProgress(location.href, target, dur);
              }
            } catch (_) {}
          }

          function releaseScrubberTouchLock() {
            if (scrubberTouchActive) {
              window.__tlLastUserSeekAt = Date.now();
              updateScrubberTouchLock(false);
              if (isDedicatedWatchPage() && !adWasShowing &&
                  !window.__tlPipUserPaused &&
                  location.href !== userPausedWatchKey &&
                  location.href !== window.__tlUserPausedWatchKey &&
                  (Date.now() - lastExplicitPauseBtnAt) > 1500) {
                const { video } = getActivePlayerAndVideo();
                if (video && video.paused && !video.ended) {
                  seekResumePendingUntil = Date.now() + 5000;
                  scheduleCleanSeekResume(110);
                }
                if (Date.now() >= ignoreStaleProgressUntil) {
                  reportProgress(true);
                }
              }
            }
          }
          document.addEventListener('touchend', (e) => {
            if (barScrubState && (!e.touches || e.touches.length === 0)) {
              commitBarScrub(false);
              e.preventDefault();
              e.stopPropagation();
              e.stopImmediatePropagation();
            }
            if (!e.touches || e.touches.length === 0) {
              releaseScrubberTouchLock();
            }
            if (isDedicatedWatchPage()) {
              scheduleMenuStateChecks();
              scheduleControlsVisibilityCheck();
            }
          }, { capture: true, passive: false });
          document.addEventListener('touchcancel', () => {
            commitBarScrub(true);
            pendingPlayerTapIntent = null;
            releaseScrubberTouchLock();
          }, true);
          document.addEventListener('pointerup', (e) => {
            if (barScrubState || Date.now() < pointerBarBlockUntil || Date.now() < suppressBarClickUntil) {
              e.stopPropagation();
              e.stopImmediatePropagation();
            }
            pointerBarBlockUntil = 0;
            releaseScrubberTouchLock();
          }, true);
          document.addEventListener('pointercancel', () => {
            commitBarScrub(true);
            pointerBarBlockUntil = 0;
            pendingPlayerTapIntent = null;
            releaseScrubberTouchLock();
          }, true);
          document.addEventListener('transitionend', (e) => {
            if (!e || (e.propertyName !== 'opacity' && e.propertyName !== 'visibility')) return;
            const inLandscape = root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement;
            if (!inLandscape || !isDedicatedWatchPage()) return;
            const t = e.target;
            if (t && typeof t.closest === 'function' &&
                t.closest('#player-control-overlay, ytm-custom-control, ytm-player-controls-overlay, yt-player-controls-overlay, .player-controls-overlay, #movie_player')) {
              reportPlayerControlsVisibility();
            }
          }, true);

          document.addEventListener('dblclick', (e) => {
            if (!isDedicatedWatchPage()) return;
            const path = typeof e.composedPath === 'function' ? e.composedPath() : [];
            const target = (path && path.length > 0 ? path[0] : e.target);
            if (!target || target.nodeType !== 1) return;
            if (findInPathOrClosest(target, path, '#movie_player, .html5-video-player, #player-container-id, .player-container, ytm-custom-control, .player-controls-overlay')) {
              const now = Date.now();
              lastDoubleTapSeekAt = now;
              window.__tlLastUserSeekAt = now;
              lastUserPlayerTapAt = 0;
              if (location.href !== userPausedWatchKey &&
                  location.href !== window.__tlUserPausedWatchKey &&
                  !window.__tlPipUserPaused &&
                  (now - lastExplicitPauseBtnAt) > 1200) {
                seekResumePendingUntil = now + 8000;
              }
            }
          }, true);

          // Fast-path click interceptor: supports Shadow DOM composedPath so video/channel taps route cleanly.
          document.addEventListener('click', (e) => {
            const path = typeof e.composedPath === 'function' ? e.composedPath() : [];
            const target = (path && path.length > 0 ? path[0] : e.target);
            if (!target || target.nodeType !== 1) return;

            if (isDedicatedWatchPage()) {
              scheduleMenuStateChecks();
              scheduleControlsVisibilityCheck();
            }

            // Ignore clicks inside editable fields, comment text, or the video player controls
            if (findInPathOrClosest(target, path, 'input, textarea, [contenteditable="true"], ytm-comment-renderer, ytm-comment-thread-renderer')) {
              return;
            }
            if (Date.now() < suppressBarClickUntil) {
              e.preventDefault();
              e.stopPropagation();
              e.stopImmediatePropagation();
              return;
            }
            if (findInPathOrClosest(target, path, PLAYER_AND_SHORTS_CONTAINER_SELECTOR)) {
              window.__tlLastPlayerTouchAt = Date.now();
              const clickedMinimizeBtn = findInPathOrClosest(
                target,
                path,
                'button[aria-label*="Minimize" i], button[aria-label*="Collapse" i], .player-minimize-button'
              );
              if (clickedMinimizeBtn && window.__tlIsWatchContainer && window.TubeLiteBridge &&
                  typeof window.TubeLiteBridge.requestMinimize === 'function') {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                window.TubeLiteBridge.requestMinimize();
                return;
              }
              if (e.isTrusted === true && isDedicatedWatchPage()) {
                const nowTap = Date.now();
                const tapIntent = (pendingPlayerTapIntent && (nowTap - pendingPlayerTapIntent.at) < 900 && pendingPlayerTapIntent.href === location.href)
                  ? pendingPlayerTapIntent
                  : null;
                pendingPlayerTapIntent = null;
                const isShortsSurface = isShortsVideoTapSurface(target, path);
                const isExplicitPlayPause = isExplicitPlayPauseButton(target, path) || isShortsSurface || !!(tapIntent && tapIntent.isShorts);
                const clickedSwitchControl = findInPathOrClosest(
                  target,
                  path,
                  '[aria-label*="Autoplay" i], [class*="autonav" i], .ytp-autonav-toggle-button, [role="switch"]'
                );
                const clickedSeekOrScrub = !isExplicitPlayPause && !!findInPathOrClosest(
                  target,
                  path,
                  '.ytp-progress-bar, .ytp-progress-bar-container, .ytp-progress-bar-padding, ytm-progress-bar, .ytm-progress-bar, .ytm-progress-bar-line, .progress-bar, .progress-bar-line, .ytProgressBarHost, .ytProgressBarLineProgressBar, .ytProgressBarLineProgressBarLine, .ytp-scrubber-container, .ytp-scrubber-button, [role="slider"], [class*="progress-bar" i], [class*="ProgressBar" i], [class*="scrubber" i], [class*="playhead" i], .ytm-double-tap-seek, .double-tap-seek-overlay, [class*="double-tap" i], [class*="seek" i]'
                );
                const isDoubleTapTiming = !isExplicitPlayPause && (nowTap - prevPlayerTapAt) < 480;
                prevPlayerTapAt = nowTap;
                if (isDoubleTapTiming || clickedSeekOrScrub) {
                  lastDoubleTapSeekAt = nowTap;
                  window.__tlLastUserSeekAt = nowTap;
                  lastUserPlayerTapAt = 0;
                  if (location.href !== userPausedWatchKey &&
                      location.href !== window.__tlUserPausedWatchKey &&
                      !window.__tlPipUserPaused &&
                      (nowTap - lastExplicitPauseBtnAt) > 1200) {
                    seekResumePendingUntil = nowTap + 8000;
                  }
                } else if (!clickedSwitchControl) {
                  lastUserPlayerTapAt = nowTap;
                }
                const { player, video } = getActivePlayerAndVideo();
                if (isExplicitPlayPause) {
                  const wantResume = tapIntent ? tapIntent.wantResume : !!(video && video.paused && !video.ended);
                  if (wantResume && (!video || !video.ended)) {
                    lastExplicitPauseBtnAt = 0;
                    window.__tlExplicitPauseBtnAt = 0;
                    lastNonSeekPauseSetAt = 0;
                    window.__tlExplicitPlayTapAt = Date.now();
                    userPausedWatchKey = '';
                    window.__tlUserPausedWatchKey = '';
                    window.__tlPipUserPaused = false;
                    seekResumePendingUntil = 0;
                    if (isShortsSurface || (tapIntent && tapIntent.isShorts) || isShortsRoute()) {
                      const expectedHref = location.href;
                      [140, 320, 580].forEach((ms) => {
                        setTimeout(() => {
                          if (location.href !== expectedHref || !isShortsRoute()) return;
                          if (window.__tlUserPausedWatchKey === expectedHref || userPausedWatchKey === expectedHref) return;
                          const cur = getActivePlayerAndVideo();
                          if (cur.video && cur.video.paused && !cur.video.ended) {
                            const apiPlayer = (cur.player && typeof cur.player.playVideo === 'function')
                              ? cur.player
                              : (player && typeof player.playVideo === 'function'
                                  ? player
                                  : document.querySelector('#shorts-player, #movie_player'));
                            playVideoSafely(apiPlayer || cur.player || player, cur.video);
                            if (cur.video.paused && typeof window.__tlOrigMediaPlay === 'function') {
                              try {
                                const p = window.__tlOrigMediaPlay.call(cur.video);
                                if (p && typeof p.catch === 'function') p.catch(() => {});
                              } catch (_) {}
                            }
                            reportPlaybackState(true);
                          }
                        }, ms);
                      });
                    }
                  } else if (video && !video.ended) {
                    window.__tlExplicitPlayTapAt = 0;
                    const pNow = Date.now();
                    lastExplicitPauseBtnAt = pNow;
                    window.__tlExplicitPauseBtnAt = pNow;
                    window.__tlProtectPlaybackUntil = 0;
                    seekResumePendingUntil = 0;
                    userPausedWatchKey = location.href;
                    window.__tlUserPausedWatchKey = location.href;
                    cancelWatchKickstarts();
                  }
                } else if (!clickedSwitchControl && video && video.paused && !video.ended && (video.currentTime || 0) >= 0.25 && userPausedWatchKey === location.href) {
                  // Clicking anywhere else on a paused video must NOT resume playback.
                  userPausedWatchKey = location.href;
                  window.__tlUserPausedWatchKey = location.href;
                  cancelWatchKickstarts();
                }
              }
              return;
            }

            const linkEl = findInPathOrClosest(target, path, 'a[href]');
            const trigger = findInPathOrClosest(
              target,
              path,
              'button, a, ytm-menu-item, ytm-menu-service-item-renderer, yt-list-item-view-model, ytm-toggle-button-renderer, yt-button-view-model, [role="menuitem"], [role="button"]'
            ) || linkEl;
            if (!trigger) return;

            if (trigger.tagName !== 'A' && !trigger.closest('#movie_player, ytm-custom-control') &&
                captureOverflowCardContextIfApplicable(trigger, path)) {
              const ctx = lastOverflowCardContext;
              const isCardMenu = !!(
                ctx &&
                (Date.now() - ctx.capturedAt) < 1200 &&
                (ctx.url || ctx.videoId)
              );
              const bridgeHasCardMenu = !!(
                window.TubeLiteBridge &&
                typeof window.TubeLiteBridge.requestOpenCardMenu === 'function'
              );
              if (isCardMenu && bridgeHasCardMenu) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                closeOpenBottomSheet();
                [40, 120].forEach(ms => setTimeout(closeOpenBottomSheet, ms));
                const targetUrl = ctx.url || ('https://m.youtube.com/watch?v=' + ctx.videoId);
                window.TubeLiteBridge.requestOpenCardMenu(
                  targetUrl,
                  ctx.title || '',
                  ctx.channelName || '',
                  ctx.channelUrl || ''
                );
                return;
              }
            }

            // Route watch <-> browse smoothly between persistent Watch WebView and Browse WebView.
            const rawAttrHref = (linkEl ? linkEl.getAttribute('href') : trigger.getAttribute('href')) || '';
            const rawHref = rawAttrHref.toLowerCase();
            if (rawHref.includes('/watch?') || rawHref.includes('/live/')) {
              if (!window.__tlIsWatchContainer) {
                try {
                  document.querySelectorAll('video').forEach(v => {
                    if (isInlineFeedPreviewVideo(v)) {
                      try { v.autoplay = false; v.pause(); } catch (_) {}
                    }
                  });
                } catch (_) {}
                if (e.isTrusted === true && window.TubeLiteBridge && typeof window.TubeLiteBridge.requestOpenVideo === 'function') {
                  try {
                    const absWatchUrl = new URL(rawAttrHref, location.origin).href;
                    e.preventDefault();
                    e.stopPropagation();
                    e.stopImmediatePropagation();
                    window.TubeLiteBridge.requestOpenVideo(absWatchUrl);
                    return;
                  } catch (_) {}
                }
              }
              return;
            }
            if (rawHref.startsWith('/shorts') ||
                rawHref.includes('/playlist?') ||
                rawHref.includes('/channel/') ||
                rawHref.includes('/@') ||
                rawHref === '/' ||
                rawHref.startsWith('/?') ||
                rawHref.startsWith('/results')) {
              if (window.__tlIsWatchContainer && e.isTrusted === true &&
                  window.TubeLiteBridge && typeof window.TubeLiteBridge.requestOpenBrowseUrl === 'function') {
                try {
                  const absBrowseUrl = new URL(rawAttrHref, location.origin).href;
                  e.preventDefault();
                  e.stopPropagation();
                  e.stopImmediatePropagation();
                  window.TubeLiteBridge.requestOpenBrowseUrl(absBrowseUrl);
                  return;
                } catch (_) {}
              }
              return;
            }

            // Allow our injected menu buttons' own listeners to fire cleanly
            if (trigger.id === 'tubelite-menu-download-item' ||
                trigger.id === 'tubelite-menu-not-interested-item' ||
                (trigger.closest && trigger.closest('#tubelite-menu-download-item, #tubelite-menu-not-interested-item'))) {
              return;
            }

            const text = getCleanButtonText(trigger);
            const aria = ((trigger.getAttribute('aria-label') || '') + ' ' + (trigger.getAttribute('title') || '')).toLowerCase().trim();

            // Intercept Subscribe / Subscribed on watch pages, Shorts, AND channel pages (no sign-in required!)
            if (isExactSubscribeAction(text) || isExactSubscribeAction(aria)) {
              e.preventDefault();
              e.stopPropagation();
              e.stopImmediatePropagation();
              if (typeof window.__tubeliteProtectPlayback === 'function') {
                window.__tubeliteProtectPlayback(6000);
              }
              const ctx = getChannelContextFromPage(trigger);
              if (window.TubeLiteBridge && typeof window.TubeLiteBridge.requestToggleSubscribe === 'function') {
                window.TubeLiteBridge.requestToggleSubscribe(ctx.name, ctx.url, ctx.avatar);
              }
              [60, 240, 650].forEach((ms) => {
                setTimeout(() => {
                  dismissSignInPrompts();
                  if (typeof window.__tubeliteSyncSubscribeButtons === 'function') {
                    window.__tubeliteSyncSubscribeButtons();
                  }
                }, ms);
              });
              return;
            }

            // Capture native "Not interested" selection in Home/Browse sheets too so card hides & future feeds adapt even signed out
            if (isExactNotInterestedAction(text) || isExactNotInterestedAction(aria)) {
              if (lastOverflowCardContext && (Date.now() - lastOverflowCardContext.capturedAt) < 10000) {
                const capturedCtx = lastOverflowCardContext;
                lastNotInterestedSuppressSignInUntil = Date.now() + 2600;
                setTimeout(() => {
                  dismissSignInPrompts();
                  handleNotInterestedSelection(capturedCtx);
                }, 45);
              }
              return;
            }

            if (isDedicatedWatchPage()) {
              // Intercept Download anywhere on watch page (action bar OR three-dots menu)
              if (isExactDownloadAction(text) || isExactDownloadAction(aria)) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                if (typeof window.__tubeliteProtectPlayback === 'function') {
                  window.__tubeliteProtectPlayback(9000);
                }
                const meta = getWatchVideoMeta();
                closeOpenBottomSheet();
                if (window.TubeLiteBridge && typeof window.TubeLiteBridge.requestDownload === 'function') {
                  window.TubeLiteBridge.requestDownload(location.href, meta.title, meta.channel);
                }
                return;
              }

              // Intercept Save / Watch Later anywhere on watch page (action bar OR three-dots menu)
              if (isExactSaveAction(text) || isExactSaveAction(aria)) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                if (typeof window.__tubeliteProtectPlayback === 'function') {
                  window.__tubeliteProtectPlayback(6000);
                }
                const meta = getWatchVideoMeta();
                closeOpenBottomSheet();
                if (window.TubeLiteBridge && typeof window.TubeLiteBridge.requestSave === 'function') {
                  window.TubeLiteBridge.requestSave(location.href, meta.title, meta.channel);
                }
                return;
              }
            }

            // Detect taps on three-dots / more actions / settings buttons on Home, Search, and Watch pages
            if (captureOverflowCardContextIfApplicable(trigger, path)) {
              const ctx = lastOverflowCardContext;
              const isCardMenu = !!(
                ctx &&
                (Date.now() - ctx.capturedAt) < 1200 &&
                (ctx.url || ctx.videoId)
              );
              const bridgeHasCardMenu = !!(
                window.TubeLiteBridge &&
                typeof window.TubeLiteBridge.requestOpenCardMenu === 'function'
              );
              if (isCardMenu && bridgeHasCardMenu && !trigger.closest('#movie_player, ytm-custom-control')) {
                e.preventDefault();
                e.stopPropagation();
                e.stopImmediatePropagation();
                closeOpenBottomSheet();
                [40, 120].forEach(ms => setTimeout(closeOpenBottomSheet, ms));
                const targetUrl = ctx.url || ('https://m.youtube.com/watch?v=' + ctx.videoId);
                window.TubeLiteBridge.requestOpenCardMenu(
                  targetUrl,
                  ctx.title || '',
                  ctx.channelName || '',
                  ctx.channelUrl || ''
                );
                return;
              }
              [20, 80, 160, 280, 450, 750, 1100, 1600].forEach(ms => setTimeout(injectDownloadMenuItem, ms));
            }
          }, true);

          // Observe structural DOM additions and dialog/sheet visibility attribute toggles without waking JS on progress-bar style/class ticks.
          const observer = new MutationObserver(onRootMutations);
          observer.observe(root, {
            childList: true,
            subtree: true,
            attributes: true,
            attributeFilter: ['opened', 'open', 'hidden', 'aria-hidden', 'aria-expanded', 'visibility']
          });

          // Power-efficient settings-menu & landscape-controls visibility check
          setInterval(() => {
            if (document.hidden || !isDedicatedWatchPage()) return;
            const inLandscape = root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement;
            if (inLandscape && ((Date.now() - lastUserPlayerTapAt) < 8000 || lastControlsVisible === true)) {
              attachControlsObserver();
              reportPlayerControlsVisibility();
            }
          }, 1100);
          setInterval(() => {
            if (document.hidden || !isDedicatedWatchPage()) return;
            const inLandscape = root.getAttribute('data-tubelite-landscape-watch') === 'true' || !!document.fullscreenElement;
            if (lastVideoMenuOpen === true ||
                (Date.now() - lastUserPlayerTapAt) < 5500 ||
                (Date.now() - lastOverflowTapAt) < 5500 ||
                (inLandscape && (Date.now() - menuSurfaceInteractionAt) < 6000)) {
              reportVideoMenuState();
            }
          }, 1250);
          setInterval(() => {
            if (document.hidden) return;
            if (brandingDirty) {
              applyTubeLiteBranding(false);
            }
            if ((Date.now() - lastOverflowTapAt) < 4800 || activeInjectedMenuBtn) {
              injectDownloadMenuItem();
            }
            const onWatch = isDedicatedWatchPage();
            if (onWatch) {
              const { video } = getActivePlayerAndVideo();
              const isPausedIdle = !!(video && video.paused && !adWasShowing && (Date.now() - lastUserPlayerTapAt) > 2500);
              if (!isPausedIdle) {
                handleVideoAdsFast();
                window.__tubeliteApplyPlayerSettings(false);
                reportVideoMetadata();
                reportPlaybackState();
              }
              if (lastVideoMenuOpen === true) {
                reportVideoMenuState();
              }
            } else {
              window.__tubeliteEnforceFeedPlayback();
              applyNotInterestedFeedFilter();
            }
          }, 2500);

          window.__tubeliteNavigateSpa = function(targetUrl) {
            try {
              const u = new URL(targetUrl, location.origin);
              if (!u.hostname || !u.hostname.endsWith('youtube.com')) return false;
              const rel = (u.pathname || '/') + (u.search || '') + (u.hash || '');
              const targetKey = (u.pathname || '/') + (u.search || '');
              const beforeKey = (location.pathname || '/') + (location.search || '');
              if (targetKey === beforeKey) return false;
              const app = document.querySelector('ytm-app') || document.body;
              if (!app) return false;
              const a = document.createElement('a');
              a.setAttribute('href', rel);
              a.style.cssText = 'position:fixed;left:-9999px;top:-9999px;width:1px;height:1px;opacity:0;';
              app.appendChild(a);
              a.click();
              if (a.parentNode) a.parentNode.removeChild(a);
              const afterKey = (location.pathname || '/') + (location.search || '');
              return afterKey !== beforeKey;
            } catch (_) {
              return false;
            }
          };

          window.__tubeliteSyncAll();
          [180, 650, 1800].forEach(ms => setTimeout(recolorYouTubeRedToBlue, ms));
          if (isDedicatedWatchPage()) {
            scheduleWatchKickstarts();
          }
        })();
        """.trimIndent()
    }

    fun buildNavigateSpaScript(url: String): String {
        val escaped = url
            .replace("\\", "\\\\")
            .replace("'", "\\'")
            .replace("\n", "")
            .replace("\r", "")
        return """
        (function() {
          if (typeof window.__tubeliteNavigateSpa === 'function') {
            return window.__tubeliteNavigateSpa('$escaped');
          }
          return false;
        })();
        """.trimIndent()
    }

    fun buildFocusSearchScript(): String {
        return """
        (function() {
          const searchBtn = document.querySelector(
            'button.topbar-menu-button-avatar-button, button[aria-label*="Search"], .search-icon-button, ytm-mobile-topbar-renderer button[aria-label*="search" i]'
          );
          if (searchBtn) {
            searchBtn.click();
            setTimeout(() => {
              const input = document.querySelector('input[type="search"], input[name="search_query"], .searchbox-input');
              if (input) input.focus();
            }, 150);
            return true;
          }
          const input = document.querySelector('input[type="search"], input[name="search_query"], .searchbox-input');
          if (input) {
            input.focus();
            input.click();
            return true;
          }
          return false;
        })();
        """.trimIndent()
    }

    /**
     * Toggles the single Watch WebView cleanly between Normal Watch mode and minimized 16:9
     * floating Mini-Player mode with zero reload and zero pause.
     */
    fun buildSetWatchMiniModeScript(enabled: Boolean): String {
        val flag = if (enabled) "true" else "false"
        return """
        (function() {
          window.__tlWatchMiniActive = $flag;
          window.__tlPipChangedAt = Date.now();
          const root = document.documentElement;
          if ($flag) {
            try { window.scrollTo(0, 0); } catch (_) {}
            root.setAttribute('data-tubelite-mini-watch', 'true');
          } else {
            root.removeAttribute('data-tubelite-mini-watch');
          }
          function ensureWatchContinue() {
            if (window.__tlPipUserPaused) return;
            const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
            const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
            try { if (p && typeof p.playVideo === 'function') p.playVideo(); } catch (_) {}
            if (v && v.paused && !v.ended) {
              const pr = v.play();
              if (pr && typeof pr.catch === 'function') pr.catch(() => {});
            }
          }
          if ($flag) {
            ensureWatchContinue();
            [50, 150, 320, 600].forEach(ms => {
              setTimeout(() => {
                if (window.__tlWatchMiniActive && !window.__tlPipUserPaused) ensureWatchContinue();
              }, ms);
            });
          } else {
            try { window.dispatchEvent(new Event('resize')); } catch (_) {}
          }
        })();
        """.trimIndent()
    }

    /**
     * Toggles mute/unmute on the persistent Watch/Mini-Player video element and returns the new state.
     */
    fun buildWatchToggleMuteScript(): String {
        return """
        (function() {
          const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
          const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
          if (!v) return false;
          const nextMuted = !v.muted;
          window.__tlUserMuted = nextMuted;
          try {
            if (nextMuted) {
              if (p && typeof p.mute === 'function') p.mute();
              v.muted = true;
            } else {
              if (p && typeof p.unMute === 'function') p.unMute();
              v.muted = false;
              if (v.volume === 0) v.volume = 1.0;
            }
          } catch (_) {}
          if (window.TubeLiteBridge && typeof window.TubeLiteBridge.setMuteState === 'function') {
            window.TubeLiteBridge.setMuteState(!!v.muted);
          }
          return !!v.muted;
        })();
        """.trimIndent()
    }

    /**
     * Stops playback cleanly when dismissing the floating Watch/Mini player.
     */
    fun buildStopWatchPlaybackScript(): String {
        return """
        (function() {
          window.__tlWatchMiniActive = false;
          window.__tlPipActive = false;
          window.__tlPipAllowPause = true;
          window.__tlPipUserPaused = true;
          document.documentElement.removeAttribute('data-tubelite-mini-watch');
          document.documentElement.removeAttribute('data-tubelite-pip');
          document.documentElement.removeAttribute('data-tubelite-landscape-watch');
          document.documentElement.removeAttribute('data-tubelite-locked');
          const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
          try { if (p && typeof p.stopVideo === 'function') p.stopVideo(); } catch (_) {}
          document.querySelectorAll('video').forEach(v => {
            try {
              if (typeof window.__tlOrigMediaPause === 'function') window.__tlOrigMediaPause.call(v);
              else v.pause();
              v.removeAttribute('src');
              v.load();
            } catch (_) {}
          });
          window.__tlPipAllowPause = false;
        })();
        """.trimIndent()
    }

    /**
     * Toggles full-bleed 16:9 YouTube player layout and visibility guard for out-of-app Android system PiP.
     */
    fun buildSetPipModeScript(enabled: Boolean): String {
        val flag = if (enabled) "true" else "false"
        return """
        (function() {
          window.__tlPipActive = $flag;
          window.__tlPipChangedAt = Date.now();
          if ($flag) window.__tlPipUserPaused = false;
          document.documentElement.setAttribute('data-tubelite-pip', '$flag');
          function ensurePipPlaying() {
            if (window.__tlPipUserPaused) return;
            const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
            const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
            try { if (p && typeof p.playVideo === 'function') p.playVideo(); } catch (_) {}
            if (v && v.paused && !v.ended) {
              const pr = v.play();
              if (pr && typeof pr.catch === 'function') pr.catch(() => {});
            }
          }
          if ($flag) {
            ensurePipPlaying();
            [60, 180, 400, 750, 1200].forEach(ms => {
              setTimeout(() => {
                if (window.__tlPipActive && !window.__tlPipUserPaused) ensurePipPlaying();
              }, ms);
            });
          } else {
            [80, 260, 600].forEach(ms => {
              setTimeout(() => {
                if (!window.__tlPipActive && !window.__tlPipUserPaused) ensurePipPlaying();
              }, ms);
            });
          }
        })();
        """.trimIndent()
    }

    /**
     * Toggles play/pause on the main Watch player from System PiP RemoteAction controls.
     */
    fun buildMainTogglePlayScript(): String {
        return """
        (function() {
          const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
          const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
          if (!v) return false;
          if (v.paused || v.ended) {
            window.__tlPipUserPaused = false;
            window.__tlExplicitPlayTapAt = Date.now();
            if (typeof window.__tubeliteClearUserPause === 'function') window.__tubeliteClearUserPause();
            try { if (p && typeof p.playVideo === 'function') p.playVideo(); } catch (_) {}
            if (v.paused) {
              const pr = v.play();
              if (pr && typeof pr.catch === 'function') pr.catch(() => {});
            }
            if (window.TubeLiteBridge) window.TubeLiteBridge.setPlayingState(true);
            return true;
          } else {
            window.__tlPipUserPaused = true;
            window.__tlUserPausedWatchKey = location.href;
            window.__tlPipAllowPause = true;
            try { if (p && typeof p.pauseVideo === 'function') p.pauseVideo(); } catch (_) {}
            if (!v.paused) {
              try {
                if (typeof window.__tlOrigMediaPause === 'function') window.__tlOrigMediaPause.call(v);
                else v.pause();
              } catch (_) {}
            }
            window.__tlPipAllowPause = false;
            if (window.TubeLiteBridge) window.TubeLiteBridge.setPlayingState(false);
            return false;
          }
        })();
        """.trimIndent()
    }

    /**
     * Seeks the main Watch player forward or backward from System PiP RemoteAction controls.
     */
    fun buildMainSeekByScript(deltaSeconds: Int): String {
        return """
        (function() {
          const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
          const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
          if (!v) return false;
          const pDur = (p && typeof p.getDuration === 'function') ? p.getDuration() : NaN;
          const dur = (Number.isFinite(pDur) && pDur > 0) ? pDur : (Number.isFinite(v.duration) ? v.duration : 0);
          const pCur = (p && typeof p.getCurrentTime === 'function') ? p.getCurrentTime() : NaN;
          const cur = (Number.isFinite(pCur) && pCur >= 0) ? pCur : (Number.isFinite(v.currentTime) ? v.currentTime : 0);
          let target = Math.max(0, cur + ($deltaSeconds));
          if (dur > 3) target = Math.min(dur - 1.5, target);
          else if (dur > 1) target = Math.min(dur - 0.5, target);
          try {
            window.__tlLastUserSeekAt = Date.now();
            window.__tlSeekGen = (window.__tlSeekGen || 0) + 1;
            if (p && typeof p.seekTo === 'function') {
              p.seekTo(target, true);
            } else if (v.readyState >= 1) {
              v.currentTime = target;
            }
            if (window.TubeLiteBridge) {
              window.TubeLiteBridge.reportPlaybackProgress(location.href, target, dur);
            }
            if (!window.__tlPipUserPaused && v.paused && !v.seeking && !v.ended) {
              if (p && typeof p.playVideo === 'function') p.playVideo();
              else {
                const pr = v.play();
                if (pr && typeof pr.catch === 'function') pr.catch(() => {});
              }
            }
            return true;
          } catch (_) {
            return false;
          }
        })();
        """.trimIndent()
    }

    /**
     * Toggles full-viewport immersive watch layout when the user rotates to landscape on a Watch page.
     */
    fun buildSetLandscapeWatchScript(enabled: Boolean): String {
        val flag = if (enabled) "true" else "false"
        return """
        (function() {
          const root = document.documentElement;
          const prev = root.getAttribute('data-tubelite-landscape-watch') === 'true';
          window.__tlTransitionPauseUntil = Date.now() + 340;
          if ($flag) {
            root.setAttribute('data-tubelite-landscape-watch', 'true');
          } else {
            root.removeAttribute('data-tubelite-landscape-watch');
          }
          function wakeLandscapeControlsOnce() {
            try {
              if (document.documentElement.getAttribute('data-tubelite-locked') === 'true') return;
              const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
              if (p && typeof p.wakeUpControls === 'function') p.wakeUpControls();
              const overlay = document.querySelector('#player-control-overlay, ytm-custom-control, .player-controls-overlay, #movie_player');
              if (overlay && typeof overlay.dispatchEvent === 'function') {
                overlay.dispatchEvent(new MouseEvent('mousemove', { bubbles: true, cancelable: true }));
              }
            } catch (_) {}
          }
          requestAnimationFrame(function() {
            try { window.dispatchEvent(new Event('resize')); } catch (_) {}
            if ($flag) wakeLandscapeControlsOnce();
            if (typeof window.__tlReportControlsVisibility === 'function') {
              window.__tlReportControlsVisibility();
            }
          });
          if (window.__tlLandscapeResizeTimer) clearTimeout(window.__tlLandscapeResizeTimer);
          window.__tlLandscapeResizeTimer = setTimeout(function() {
            window.__tlLandscapeResizeTimer = null;
            try { window.dispatchEvent(new Event('resize')); } catch (_) {}
            if ($flag && !prev) wakeLandscapeControlsOnce();
            if (typeof window.__tlReportControlsVisibility === 'function') {
              window.__tlReportControlsVisibility();
            }
          }, 160);
        })();
        """.trimIndent()
    }

    /**
     * Toggles locked-screen mode in the active Watch/fullscreen WebView:
     * - Locked: hides all player controls and overlays while keeping video playback untouched.
     * - Unlocked: reveals controls and syncs their visibility back to Android so lock icon & controls appear together.
     */
    fun buildSetScreenLockedScript(locked: Boolean): String {
        val flag = if (locked) "true" else "false"
        return """
        (function() {
          const root = document.documentElement;
          if ($flag) {
            root.setAttribute('data-tubelite-locked', 'true');
            if (typeof window.__tlReportControlsVisibility === 'function') {
              window.__tlReportControlsVisibility();
            }
          } else {
            root.removeAttribute('data-tubelite-locked');
            try {
              const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
              if (p && typeof p.wakeUpControls === 'function') p.wakeUpControls();
              if (p && typeof p.showControls === 'function') p.showControls();
              const overlay = document.querySelector('#player-control-overlay, ytm-custom-control, .player-controls-overlay, #movie_player');
              if (overlay && typeof overlay.dispatchEvent === 'function') {
                const evOpts = { bubbles: true, cancelable: true, view: window };
                if (typeof PointerEvent === 'function') {
                  overlay.dispatchEvent(new PointerEvent('pointermove', evOpts));
                }
                overlay.dispatchEvent(new MouseEvent('mousemove', evOpts));
              }
              setTimeout(function() {
                if (document.documentElement.getAttribute('data-tubelite-locked') === 'true') return;
                const vis = (typeof window.__tlDetectPlayerControlsVisible === 'function')
                  ? window.__tlDetectPlayerControlsVisible()
                  : true;
                if (!vis) {
                  const bg = document.querySelector('.player-controls-background, .player-controls-background-container, #player-control-overlay, ytm-custom-control');
                  if (bg && typeof bg.click === 'function') {
                    const lp = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
                    const v = (lp && (lp.querySelector('video.html5-main-video') || lp.querySelector('video'))) || document.querySelector('video');
                    const wasPlaying = !!(v && !v.paused && !v.ended);
                    bg.click();
                    if (wasPlaying && v && v.paused && !v.ended) {
                      try {
                        if (lp && typeof lp.playVideo === 'function') lp.playVideo();
                        else {
                          const pr = v.play();
                          if (pr && typeof pr.catch === 'function') pr.catch(() => {});
                        }
                      } catch (_) {}
                    }
                  }
                }
                if (typeof window.__tlReportControlsVisibility === 'function') {
                  window.__tlReportControlsVisibility();
                }
              }, 45);
            } catch (_) {}
            if (typeof window.__tlReportControlsVisibility === 'function') {
              window.__tlReportControlsVisibility();
            }
          }
        })();
        """.trimIndent()
    }

    /**
     * Applies smooth GPU scale + pan transform to the active video element using cached bounds
     * and zero root CSS variable invalidation so pinch & post-fill panning stay 60fps.
     */
    fun buildSetVideoZoomScript(
        scale: Float,
        panNormX: Float,
        panNormY: Float,
        animated: Boolean
    ): String {
        val safeScale = scale.coerceIn(1.0f, 4.0f)
        val safeX = panNormX.coerceIn(-2.0f, 2.0f)
        val safeY = panNormY.coerceIn(-2.0f, 2.0f)
        val animFlag = if (animated) "true" else "false"
        return """
        (function() {
          if (typeof window.__tlApplyZoomFast !== 'function') {
            window.__tlZoomState = window.__tlZoomState || {
              videos: [],
              containers: [],
              player: null,
              hw: 1,
              hh: 1,
              vW: 1,
              vH: 1,
              measuredAt: 0,
              active: false
            };
            window.__tlApplyZoomFast = function(s, px, py, anim) {
              const st = window.__tlZoomState;
              const root = document.documentElement;
              const now = Date.now();
              const isActive = s > 1.005 || Math.abs(px) > 0.001 || Math.abs(py) > 0.001;
              const stale = !st.videos.length || !st.videos[0] || !st.videos[0].isConnected ||
                (st.videos[0].videoWidth || 0) === 0 || (now - st.measuredAt) > 450;
              if (stale) {
                const fsEl = document.fullscreenElement || document.webkitFullscreenElement;
                const player = document.querySelector('#movie_player') ||
                  document.querySelector('.html5-video-player') ||
                  (fsEl && fsEl.tagName !== 'VIDEO' ? fsEl : null) ||
                  document.querySelector('ytm-player');
                const candidates = [];
                const seen = new Set();
                function pushVideo(el) {
                  if (el && el.tagName === 'VIDEO' && !seen.has(el)) {
                    seen.add(el);
                    candidates.push(el);
                  }
                }
                if (fsEl && fsEl.tagName === 'VIDEO') pushVideo(fsEl);
                if (player) {
                  pushVideo(player.querySelector('video.html5-main-video'));
                  player.querySelectorAll('video').forEach(pushVideo);
                }
                document.querySelectorAll('ytm-player video, #player-container-id video, #movie_player video, video.html5-main-video').forEach(pushVideo);
                if (candidates.length === 0) pushVideo(document.querySelector('video'));
                candidates.sort(function(a, b) {
                  const sa = ((a.readyState > 0 && a.videoWidth > 0) ? 4 : 0) + (!a.paused ? 2 : 0) + (a.videoWidth > 0 ? 1 : 0);
                  const sb = ((b.readyState > 0 && b.videoWidth > 0) ? 4 : 0) + (!b.paused ? 2 : 0) + (b.videoWidth > 0 ? 1 : 0);
                  return sb - sa;
                });
                const containers = [];
                const seenContainers = new Set();
                for (let i = 0; i < candidates.length; i++) {
                  const vc = candidates[i].closest ? candidates[i].closest('.html5-video-container') : null;
                  if (vc && !seenContainers.has(vc)) {
                    seenContainers.add(vc);
                    containers.push(vc);
                  }
                }
                st.videos = candidates;
                st.containers = containers;
                st.player = player;
                const video = candidates[0] || null;
                const pc = document.getElementById('player-container-id');
                const host = (pc && pc.getBoundingClientRect().width > 0 ? pc : null) || fsEl || player || root;
                const hostRect = host.getBoundingClientRect();
                const hw = Math.max(hostRect.width || 0, window.innerWidth || 0, 1);
                const hh = Math.max(hostRect.height || 0, window.innerHeight || 0, 1);
                let vW = hw;
                let vH = hh;
                if (video) {
                  const nw = video.videoWidth || 0;
                  const nh = video.videoHeight || 0;
                  if (nw > 0 && nh > 0) {
                    const cAspect = hw / Math.max(1, hh);
                    const nAspect = nw / Math.max(1, nh);
                    if (cAspect > nAspect) {
                      vH = hh;
                      vW = hh * nAspect;
                    } else {
                      vW = hw;
                      vH = hw / nAspect;
                    }
                  } else {
                    vW = video.offsetWidth || video.clientWidth || hw;
                    vH = video.offsetHeight || video.clientHeight || hh;
                  }
                }
                st.hw = hw;
                st.hh = hh;
                st.vW = vW;
                st.vH = vH;
                st.measuredAt = now;
              }
              const videos = st.videos;
              const containers = st.containers || [];
              if (!isActive) {
                if (st.active) {
                  st.active = false;
                  root.removeAttribute('data-tubelite-zoom-active');
                }
                for (let i = 0; i < containers.length; i++) {
                  try {
                    const cs = containers[i].style;
                    cs.removeProperty('transform');
                    cs.removeProperty('transform-origin');
                    cs.removeProperty('transition');
                    cs.removeProperty('will-change');
                    cs.removeProperty('width');
                    cs.removeProperty('height');
                    cs.removeProperty('top');
                    cs.removeProperty('left');
                    cs.removeProperty('overflow');
                  } catch (_) {}
                }
                for (let i = 0; i < videos.length; i++) {
                  try {
                    const vs = videos[i].style;
                    vs.removeProperty('transform');
                    vs.removeProperty('transform-origin');
                    vs.removeProperty('transition');
                    vs.removeProperty('will-change');
                    vs.removeProperty('width');
                    vs.removeProperty('height');
                    vs.removeProperty('top');
                    vs.removeProperty('left');
                    vs.removeProperty('object-fit');
                  } catch (_) {}
                }
                return;
              }
              if (!st.active) {
                st.active = true;
                root.setAttribute('data-tubelite-zoom-active', 'true');
                if (st.player && st.player.style) {
                  try { st.player.style.setProperty('overflow', 'hidden', 'important'); } catch (_) {}
                }
              }
              const maxTx = Math.max(0, (st.vW * s - st.hw) / 2);
              const maxTy = Math.max(0, (st.vH * s - st.hh) / 2);
              const tx = Math.max(-maxTx, Math.min(maxTx, px * st.hw));
              const ty = Math.max(-maxTy, Math.min(maxTy, py * st.hh));
              const transformVal = 'translate3d(' + tx.toFixed(1) + 'px, ' + ty.toFixed(1) + 'px, 0) scale(' + s.toFixed(4) + ')';
              const transVal = anim ? 'transform 0.18s cubic-bezier(0.22, 1, 0.36, 1)' : 'none';
              if (containers.length > 0) {
                for (let i = 0; i < containers.length; i++) {
                  const cs = containers[i].style;
                  if (cs) {
                    cs.setProperty('position', 'absolute', 'important');
                    cs.setProperty('top', '0px', 'important');
                    cs.setProperty('left', '0px', 'important');
                    cs.setProperty('width', '100%', 'important');
                    cs.setProperty('height', '100%', 'important');
                    cs.setProperty('overflow', 'visible', 'important');
                    cs.setProperty('transform-origin', 'center center', 'important');
                    cs.setProperty('will-change', 'transform', 'important');
                    cs.setProperty('transition', transVal, 'important');
                    cs.setProperty('transform', transformVal, 'important');
                  }
                }
                for (let i = 0; i < videos.length; i++) {
                  const vStyle = videos[i].style;
                  if (vStyle) {
                    vStyle.setProperty('position', 'absolute', 'important');
                    vStyle.setProperty('top', '0px', 'important');
                    vStyle.setProperty('left', '0px', 'important');
                    vStyle.setProperty('width', '100%', 'important');
                    vStyle.setProperty('height', '100%', 'important');
                    vStyle.setProperty('object-fit', 'contain', 'important');
                    vStyle.removeProperty('transform');
                    vStyle.removeProperty('transition');
                  }
                }
              } else {
                for (let i = 0; i < videos.length; i++) {
                  const vStyle = videos[i].style;
                  if (vStyle) {
                    vStyle.setProperty('top', '0px', 'important');
                    vStyle.setProperty('left', '0px', 'important');
                    vStyle.setProperty('width', '100%', 'important');
                    vStyle.setProperty('height', '100%', 'important');
                    vStyle.setProperty('object-fit', 'contain', 'important');
                    vStyle.setProperty('transform-origin', 'center center', 'important');
                    vStyle.setProperty('will-change', 'transform', 'important');
                    vStyle.setProperty('transition', transVal, 'important');
                    vStyle.setProperty('transform', transformVal, 'important');
                  }
                }
              }
            };
          }
          window.__tlApplyZoomFast($safeScale, $safeX, $safeY, $animFlag);
        })();
        """.trimIndent()
    }

    /**
     * Computes exact "Zoom to fill" scale factor from video aspect ratio vs landscape viewport ratio.
     */
    fun buildQueryZoomFillScaleScript(): String {
        return """
        (function() {
          const fsEl = document.fullscreenElement || document.webkitFullscreenElement;
          const player = document.querySelector('#movie_player') ||
            document.querySelector('.html5-video-player') ||
            (fsEl && fsEl.tagName !== 'VIDEO' ? fsEl : null) ||
            document.querySelector('ytm-player');
          const allVideos = Array.prototype.slice.call(
            document.querySelectorAll('#movie_player video, .html5-video-player video, ytm-player video, video.html5-main-video, video')
          );
          allVideos.sort(function(a, b) {
            const sa = ((a.readyState > 0 && a.videoWidth > 0) ? 4 : 0) + (!a.paused ? 2 : 0) + (a.videoWidth > 0 ? 1 : 0);
            const sb = ((b.readyState > 0 && b.videoWidth > 0) ? 4 : 0) + (!b.paused ? 2 : 0) + (b.videoWidth > 0 ? 1 : 0);
            return sb - sa;
          });
          const video = allVideos[0] || (fsEl && fsEl.tagName === 'VIDEO' ? fsEl : null);
          if (!video) return '1.25';
          const pc = document.getElementById('player-container-id');
          const host = (pc && pc.getBoundingClientRect().width > 0 ? pc : null) || fsEl || player || document.documentElement;
          const rect = host.getBoundingClientRect();
          const vw = rect.width || window.innerWidth || 1;
          const vh = rect.height || window.innerHeight || 1;
          const nw = video.videoWidth || 16;
          const nh = video.videoHeight || 9;
          const hostAspect = vw / Math.max(1, vh);
          const videoAspect = nw / Math.max(1, nh);
          const ratio = hostAspect >= videoAspect ? (hostAspect / videoAspect) : (videoAspect / hostAspect);
          if (!Number.isFinite(ratio) || ratio <= 1.04) return '1.25';
          const clamped = Math.min(3.5, Math.max(1.08, Math.round(ratio * 100) / 100));
          return String(clamped);
        })();
        """.trimIndent()
    }

    /**
     * Reads current time & total duration (seconds) of the active player for live swipe scrubbing.
     */
    fun buildGetVideoTimeStateScript(): String {
        return """
        (function() {
          const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
          const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
          if (!v) return '0|0';
          const pCur = (p && typeof p.getCurrentTime === 'function') ? p.getCurrentTime() : NaN;
          const pDur = (p && typeof p.getDuration === 'function') ? p.getDuration() : NaN;
          const curRaw = (Number.isFinite(pCur) && pCur >= 0) ? pCur : v.currentTime;
          const durRaw = (Number.isFinite(pDur) && pDur > 0) ? pDur : v.duration;
          const cur = Number.isFinite(curRaw) ? Math.max(0, Math.round(curRaw)) : 0;
          const dur = Number.isFinite(durRaw) ? Math.max(0, Math.round(durRaw)) : 0;
          return cur + '|' + dur;
        })();
        """.trimIndent()
    }

    /**
     * Reads exact live 'currentSec|durationSec' at the start of a horizontal scrub and arms a safety auto-clear timer.
     */
    fun buildBeginNativeScrubScript(): String {
        return """
        (function() {
          try {
            window.__tlLastPlayerTouchAt = Date.now();
            if (window.__tlScrubExpireTimer) clearTimeout(window.__tlScrubExpireTimer);
            document.documentElement.setAttribute('data-tubelite-native-scrub', 'true');
            window.__tlScrubExpireTimer = setTimeout(() => {
              document.documentElement.removeAttribute('data-tubelite-native-scrub');
            }, 3500);
            const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
            const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
            if (!v) return '0|0';
            const pCur = (p && typeof p.getCurrentTime === 'function') ? p.getCurrentTime() : NaN;
            const pDur = (p && typeof p.getDuration === 'function') ? p.getDuration() : NaN;
            const curRaw = (Number.isFinite(pCur) && pCur >= 0) ? pCur : v.currentTime;
            const durRaw = (Number.isFinite(pDur) && pDur > 0) ? pDur : v.duration;
            const cur = Number.isFinite(curRaw) ? Math.max(0, Math.round(curRaw)) : 0;
            const dur = Number.isFinite(durRaw) ? Math.max(0, Math.round(durRaw)) : 0;
            return cur + '|' + dur;
          } catch (_) {
            return '0|0';
          }
        })();
        """.trimIndent()
    }

    /**
     * Lightweight preview scrub refresh (keeps progress bar awake cleanly during drag without thrashing MSE).
     */
    fun buildPreviewNativeScrubScript(targetSeconds: Int): String {
        val safeSec = targetSeconds.coerceAtLeast(0)
        return """
        (function() {
          try {
            window.__tlLastPlayerTouchAt = Date.now();
            if (window.__tlScrubExpireTimer) clearTimeout(window.__tlScrubExpireTimer);
            document.documentElement.setAttribute('data-tubelite-native-scrub', 'true');
            window.__tlScrubExpireTimer = setTimeout(() => {
              document.documentElement.removeAttribute('data-tubelite-native-scrub');
            }, 2000);
            return $safeSec >= 0;
          } catch (_) {
            return false;
          }
        })();
        """.trimIndent()
    }

    /**
     * Finalizes horizontal scrubbing: commits ONE clean seek to [targetSeconds], releases scrub lock,
     * and schedules controls/timer/extender autohide when playing.
     */
    fun buildEndNativeScrubScript(targetSeconds: Int?): String {
        val targetLiteral = targetSeconds?.coerceAtLeast(0)?.toString() ?: "null"
        return """
        (function() {
          try {
            if (window.__tlScrubExpireTimer) {
              clearTimeout(window.__tlScrubExpireTimer);
              window.__tlScrubExpireTimer = null;
            }
            document.documentElement.removeAttribute('data-tubelite-native-scrub');
            const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
            const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
            const explicitTarget = $targetLiteral;
            if (v && explicitTarget !== null) {
              const pDur = (p && typeof p.getDuration === 'function') ? p.getDuration() : NaN;
              const dur = (Number.isFinite(pDur) && pDur > 0) ? pDur : (Number.isFinite(v.duration) ? v.duration : 0);
              let target = Math.max(0, explicitTarget);
              if (dur > 3) target = Math.min(dur - 1.5, target);
              else if (dur > 1) target = Math.min(dur - 0.5, target);
              window.__tlLastUserSeekAt = Date.now();
              window.__tlSeekGen = (window.__tlSeekGen || 0) + 1;
              if (p && typeof p.seekTo === 'function') {
                p.seekTo(target, true);
              } else if (v.readyState >= 1) {
                v.currentTime = target;
              }
              if (window.TubeLiteBridge) {
                window.TubeLiteBridge.reportPlaybackProgress(location.href, target, dur);
              }
              if (!window.__tlPipUserPaused &&
                  window.__tlUserPausedWatchKey !== location.href &&
                  v.paused && !v.seeking && !v.ended) {
                if (p && typeof p.playVideo === 'function') p.playVideo();
                else {
                  const pr = v.play();
                  if (pr && typeof pr.catch === 'function') pr.catch(() => {});
                }
              }
            }
            return true;
          } catch (_) {
            document.documentElement.removeAttribute('data-tubelite-native-scrub');
            return false;
          }
        })();
        """.trimIndent()
    }

    /**
     * Seeks the active player immediately to an absolute timestamp in seconds.
     */
    fun buildSeekAbsoluteScript(targetSeconds: Int): String {
        val safeSec = targetSeconds.coerceAtLeast(0)
        return """
        (function() {
          const p = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
          const v = (p && (p.querySelector('video.html5-main-video') || p.querySelector('video'))) || document.querySelector('video');
          if (!v) return false;
          const pDur = (p && typeof p.getDuration === 'function') ? p.getDuration() : NaN;
          const dur = (Number.isFinite(pDur) && pDur > 0) ? pDur : (Number.isFinite(v.duration) ? v.duration : 0);
          let target = Math.max(0, $safeSec);
          if (dur > 3) target = Math.min(dur - 1.5, target);
          else if (dur > 1) target = Math.min(dur - 0.5, target);
          try {
            window.__tlLastUserSeekAt = Date.now();
            window.__tlSeekGen = (window.__tlSeekGen || 0) + 1;
            if (p && typeof p.seekTo === 'function') {
              p.seekTo(target, true);
            } else if (v.readyState >= 1) {
              v.currentTime = target;
            }
            if (window.TubeLiteBridge) {
              window.TubeLiteBridge.reportPlaybackProgress(location.href, target, dur);
            }
            if (!window.__tlPipUserPaused &&
                window.__tlUserPausedWatchKey !== location.href &&
                v.paused && !v.seeking && !v.ended) {
              if (p && typeof p.playVideo === 'function') p.playVideo();
              else {
                const pr = v.play();
                if (pr && typeof pr.catch === 'function') pr.catch(() => {});
              }
            }
            return true;
          } catch (_) {
            return false;
          }
        })();
        """.trimIndent()
    }

    /**
     * Seeks the active Watch/Mini-Player video smoothly to a saved History resume position.
     */
    fun buildSeekToScript(seconds: Int): String {
        val safeSec = seconds.coerceAtLeast(0)
        return """
        (function() {
          if (typeof window.__tubeliteSeekTo === 'function') {
            return window.__tubeliteSeekTo($safeSec);
          }
          const v = document.querySelector('#movie_player video.html5-main-video') || document.querySelector('video');
          if (!v || v.readyState < 1) return false;
          try {
            v.currentTime = $safeSec;
            return true;
          } catch (_) {
            return false;
          }
        })();
        """.trimIndent()
    }

    /**
     * Protects active watch playback from transient non-user pauses triggered when dialogs
     * or background download WebViews initialize.
     */
    fun buildProtectWatchPlaybackScript(durationMs: Long = 9000L): String {
        val safeMs = durationMs.coerceIn(1000L, 20000L)
        return """
        (function() {
          if (typeof window.__tubeliteProtectPlayback === 'function') {
            window.__tubeliteProtectPlayback($safeMs);
          } else {
            window.__tlProtectPlaybackUntil = Math.max(window.__tlProtectPlaybackUntil || 0, Date.now() + $safeMs);
            window.__tlUserPausedWatchKey = '';
            window.__tlPipUserPaused = false;
          }
        })();
        """.trimIndent()
    }

    companion object {
        private val BLOCKED_HOSTS = hashSetOf(
            "doubleclick.net",
            "googlesyndication.com",
            "googleadservices.com",
            "google-analytics.com",
            "adservice.google.com",
            "adservice.google.co.in",
            "pagead.googlesyndication.com",
            "pagead2.googlesyndication.com",
            "pagead.l.google.com",
            "partner.googleadservices.com",
            "tpc.googlesyndication.com",
            "ade.googlesyndication.com",
            "googletagmanager.com",
            "googletagservices.com",
            "fundingchoicesmessages.google.com",
            "2mdn.net",
            "ads.youtube.com",
            "ads.google.com",
            "ad.doubleclick.net",
            "m.doubleclick.net",
            "stats.g.doubleclick.net",
            "static.doubleclick.net",
            "mediavisor.doubleclick.net",
            "s0.2mdn.net",
            "googleads.g.doubleclick.net",
            "pubads.g.doubleclick.net",
            "securepubads.g.doubleclick.net",
            "www.googleadservices.com",
            "imasdk.googleapis.com"
        )

        private val BLOCKED_URL_SUBSTRINGS = listOf(
            "/pagead/",
            "pagead/adview",
            "pagead/conversion",
            "pagead/interaction",
            "doubleclick",
            "googleads",
            "youtubei/v1/log_event",
            "youtubei/v1/player/ad_break",
            "generate_24?ad",
            "generate_204?ad",
            "/api/stats/ads",
            "/api/stats/qoe?ad",
            "/get_midroll_info",
            "/pcs/activeview",
            "/ptracking",
            "&adformat=",
            "?adformat=",
            "&ad_type=",
            "?ad_type=",
            "&adunit=",
            "?adunit=",
            "&ad_flags=",
            "?ad_flags=",
            "&yt_ad=",
            "?yt_ad=",
            "&oad=",
            "?oad="
        )

        private val BLOCKED_YOUTUBE_PATHS = listOf(
            "/pagead/",
            "/api/stats/ads",
            "/ptracking",
            "/get_midroll_info",
            "/youtubei/v1/log_event",
            "/youtubei/v1/player/ad_break"
        )
    }
}
