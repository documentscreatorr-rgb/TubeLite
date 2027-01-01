package com.example.web

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

class WebBridge(
    private val listener: BridgeListener
) {
    interface BridgeListener {
        fun onPlaybackStateChanged(isPlaying: Boolean)
        fun onVideoMetaUpdated(url: String, title: String, channelName: String)
        fun onRouteChanged(url: String)
        fun onSwipeRefreshAllowedChanged(allowed: Boolean)
        fun onAdSkipped()
        fun onShareRequested(url: String, title: String)
        fun onDownloadRequested(url: String, title: String, channelName: String)
        fun onSaveRequested(url: String, title: String, channelName: String)
        fun onSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String)
        fun onPlaybackProgress(url: String, positionSec: Int, durationSec: Int)
        fun onOpenVideoRequested(url: String) {}
        fun onOpenBrowseUrlRequested(url: String) {}
        fun onMinimizeRequested() {}
        fun onBufferingStateChanged(isBuffering: Boolean) {}
        fun onMuteStateChanged(isMuted: Boolean) {}
        fun onVideoReady() {}
        fun onVideoMenuOpenChanged(isOpen: Boolean) {}
        fun onSimulatedFullscreenChanged(isFullscreen: Boolean) {}
        fun onScrubberTouchActiveChanged(active: Boolean) {}
        fun onPlayerControlsVisibilityChanged(visible: Boolean) {}
        fun onNotInterestedRequested(
            url: String,
            title: String,
            channelName: String,
            channelUrl: String
        ) {}
        fun onOpenCardMenuRequested(
            url: String,
            title: String,
            channelName: String,
            channelUrl: String
        ) {}
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun setPlayingState(isPlaying: Boolean) {
        mainHandler.post { listener.onPlaybackStateChanged(isPlaying) }
    }

    @JavascriptInterface
    fun updateVideoMeta(url: String?, title: String?, channelName: String?) {
        if (url.isNullOrBlank()) return
        val safeTitle = title?.trim().orEmpty()
        val safeChannel = channelName?.trim().orEmpty()
        mainHandler.post { listener.onVideoMetaUpdated(url, safeTitle, safeChannel) }
    }

    @JavascriptInterface
    fun onSpaRouteChanged(url: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post { listener.onRouteChanged(url) }
    }

    @JavascriptInterface
    fun setSwipeRefreshAllowed(allowed: Boolean) {
        mainHandler.post { listener.onSwipeRefreshAllowedChanged(allowed) }
    }

    @JavascriptInterface
    fun notifyAdSkipped() {
        mainHandler.post { listener.onAdSkipped() }
    }

    @JavascriptInterface
    fun requestNativeShare(url: String?, title: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post { listener.onShareRequested(url, title.orEmpty()) }
    }

    @JavascriptInterface
    fun requestDownload(url: String?, title: String?, channelName: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post {
            listener.onDownloadRequested(url, title.orEmpty().trim(), channelName.orEmpty().trim())
        }
    }

    @JavascriptInterface
    fun requestSave(url: String?, title: String?, channelName: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post {
            listener.onSaveRequested(url, title.orEmpty().trim(), channelName.orEmpty().trim())
        }
    }

    @JavascriptInterface
    fun requestToggleSubscribe(channelName: String?, channelUrl: String?, avatarUrl: String?) {
        mainHandler.post {
            listener.onSubscribeRequested(
                channelName.orEmpty().trim(),
                channelUrl.orEmpty().trim(),
                avatarUrl.orEmpty().trim()
            )
        }
    }

    @JavascriptInterface
    fun reportPlaybackProgress(url: String?, currentTimeSec: Double, durationSec: Double) {
        if (url.isNullOrBlank()) return
        val safePos = if (currentTimeSec.isFinite() && currentTimeSec >= 0.0) currentTimeSec.toInt() else 0
        val safeDur = if (durationSec.isFinite() && durationSec > 0.0) durationSec.toInt() else 0
        mainHandler.post { listener.onPlaybackProgress(url, safePos, safeDur) }
    }

    @JavascriptInterface
    fun requestOpenVideo(url: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post { listener.onOpenVideoRequested(url) }
    }

    @JavascriptInterface
    fun requestOpenBrowseUrl(url: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post { listener.onOpenBrowseUrlRequested(url) }
    }

    @JavascriptInterface
    fun requestMinimize() {
        mainHandler.post { listener.onMinimizeRequested() }
    }

    @JavascriptInterface
    fun setBufferingState(isBuffering: Boolean) {
        mainHandler.post { listener.onBufferingStateChanged(isBuffering) }
    }

    @JavascriptInterface
    fun setMuteState(isMuted: Boolean) {
        mainHandler.post { listener.onMuteStateChanged(isMuted) }
    }

    @JavascriptInterface
    fun notifyVideoReady() {
        mainHandler.post { listener.onVideoReady() }
    }

    @JavascriptInterface
    fun setVideoMenuOpen(isOpen: Boolean) {
        mainHandler.post { listener.onVideoMenuOpenChanged(isOpen) }
    }

    @JavascriptInterface
    fun setSimulatedFullscreen(enabled: Boolean) {
        mainHandler.post { listener.onSimulatedFullscreenChanged(enabled) }
    }

    @JavascriptInterface
    fun setScrubberTouchActive(active: Boolean) {
        mainHandler.post { listener.onScrubberTouchActiveChanged(active) }
    }

    @JavascriptInterface
    fun setPlayerControlsVisible(visible: Boolean) {
        mainHandler.post { listener.onPlayerControlsVisibilityChanged(visible) }
    }

    @JavascriptInterface
    fun requestNotInterested(url: String?, title: String?, channelName: String?, channelUrl: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post {
            listener.onNotInterestedRequested(
                url = url.trim(),
                title = title.orEmpty().trim(),
                channelName = channelName.orEmpty().trim(),
                channelUrl = channelUrl.orEmpty().trim()
            )
        }
    }

    @JavascriptInterface
    fun requestOpenCardMenu(url: String?, title: String?, channelName: String?, channelUrl: String?) {
        if (url.isNullOrBlank()) return
        mainHandler.post {
            listener.onOpenCardMenuRequested(
                url = url.trim(),
                title = title.orEmpty().trim(),
                channelName = channelName.orEmpty().trim(),
                channelUrl = channelUrl.orEmpty().trim()
            )
        }
    }

    companion object {
        const val INTERFACE_NAME = "TubeLiteBridge"
    }
}
