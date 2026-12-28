package com.example.web

import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface

/**
 * Lightweight JS bridge dedicated to the floating in-app mini-player WebView.
 */
class MiniPlayerBridge(
    private val listener: Listener
) {
    interface Listener {
        fun onMiniStateChanged(
            isPlaying: Boolean,
            currentTimeSec: Int,
            durationSec: Int,
            isBuffering: Boolean,
            isMuted: Boolean
        )
        fun onMiniVideoReady()
        fun onMiniAdSkipped()
        fun onMiniExpandRequested()
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun reportState(
        isPlaying: Boolean,
        currentTimeSec: Double,
        durationSec: Double,
        isBuffering: Boolean,
        isMuted: Boolean
    ) {
        val safeCurrent = if (currentTimeSec.isFinite() && currentTimeSec >= 0.0) currentTimeSec.toInt() else 0
        val safeDuration = if (durationSec.isFinite() && durationSec > 0.0) durationSec.toInt() else 0
        mainHandler.post {
            listener.onMiniStateChanged(isPlaying, safeCurrent, safeDuration, isBuffering, isMuted)
        }
    }

    @JavascriptInterface
    fun notifyVideoReady() {
        mainHandler.post { listener.onMiniVideoReady() }
    }

    @JavascriptInterface
    fun notifyAdSkipped() {
        mainHandler.post { listener.onMiniAdSkipped() }
    }

    @JavascriptInterface
    fun requestExpand() {
        mainHandler.post { listener.onMiniExpandRequested() }
    }

    companion object {
        const val INTERFACE_NAME = "TubeLiteMiniBridge"
    }
}
