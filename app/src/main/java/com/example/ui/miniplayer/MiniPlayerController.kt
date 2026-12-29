package com.example.ui.miniplayer

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import coil.load
import com.example.R
import com.example.adblock.AdBlockEngine
import com.example.data.repository.LibraryRepository
import com.example.databinding.LayoutMiniPlayerBinding
import com.example.web.MiniPlayerBridge
import com.example.web.YoutubeUrlHelper
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

/**
 * Manages the draggable, resizable 16:9 floating PiP-style in-app video window
 * with smooth edge snapping, swipe-to-dismiss, auto-hiding transport controls (-10s/+10s,
 * play/pause, mute, size toggle, expand), live buffering feedback, and resume saving.
 */
class MiniPlayerController(
    private val activity: AppCompatActivity,
    private val binding: LayoutMiniPlayerBinding,
    private val adBlockEngine: AdBlockEngine,
    private val repository: LibraryRepository,
    private val userAgent: String,
    private val isDarkMode: () -> Boolean,
    private val onExpandVideo: (url: String, startSeconds: Int) -> Unit,
    private val onSaveProgress: (url: String, positionSec: Int, durationSec: Int) -> Unit,
    private val onStateChanged: (isActive: Boolean, isPlaying: Boolean) -> Unit,
    private val onHandoffVideoReady: (() -> Unit)? = null
) : MiniPlayerBridge.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoHideControlsRunnable = Runnable {
        if (isActive && isPlaying && !isInSystemPip) {
            setControlsVisible(false)
        }
    }

    private var isWebViewAlive = false
    private var isHiddenByChrome = false
    private var isInSystemPip = false
    private var isLargeMode = false
    private var isMuted = false
    private var isBuffering = false
    private var controlsVisible = false
    private var userPaused = false
    private var pendingHandoffMuted = false
    private var hasInjectedMiniLoad = false
    private var activeSessionId: Long = 0L
    private var lastProgressSaveAtMs: Long = 0L
    private var lastNotifyPipAtMs: Long = 0L

    var isActive: Boolean = false
        private set

    var isPlaying: Boolean = false
        private set

    val shouldKeepPlayingInPip: Boolean
        get() = isActive && !userPaused

    var activeVideoId: String? = null
        private set

    private var activeVideoUrl: String = ""
    private var pendingStartSeconds: Int = 0
    private var currentTimeSec: Int = 0
    private var durationSec: Int = 0

    private val density: Float get() = activity.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).toInt()

    @SuppressLint("ClickableViewAccessibility")
    fun setup() {
        binding.btnMiniExpand.setOnClickListener { expand() }
        binding.btnMiniClose.setOnClickListener {
            saveCurrentProgress(force = true)
            close(animate = true)
        }
        binding.btnMiniMute.setOnClickListener {
            if (!isActive || !isWebViewAlive) return@setOnClickListener
            runCatching {
                binding.miniPlayerWebView.evaluateJavascript(
                    adBlockEngine.buildMiniToggleMuteScript()
                ) { result ->
                    updateMuteUi(result == "true")
                    if (isPlaying) scheduleAutoHideControls()
                }
            }
        }
        binding.btnMiniResize.setOnClickListener {
            if (!isActive || isInSystemPip) return@setOnClickListener
            isLargeMode = !isLargeMode
            applyFloatingCardLayout()
            clampCardWithinParent()
            if (isPlaying) scheduleAutoHideControls()
        }
        binding.btnMiniRewind.setOnClickListener {
            seekBy(-10)
        }
        binding.btnMiniForward.setOnClickListener {
            seekBy(10)
        }
        binding.btnMiniPlayPause.setOnClickListener {
            togglePlayPauseInternal()
        }

        binding.miniVideoContainer.addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0 && (w != oldRight - oldLeft || h != oldBottom - oldTop)) {
                updateWebViewScale(w, h)
            }
        }

        setupDragAndTapGestures()
    }

    fun prewarm() {
        if (!activity.isFinishing && !activity.isDestroyed) {
            ensureWebViewConfigured()
        }
    }

    fun notifyEnteringPip() {
        if (!isActive || !isWebViewAlive || userPaused) return
        val now = System.currentTimeMillis()
        if (now - lastNotifyPipAtMs < 300L) return
        lastNotifyPipAtMs = now
        binding.miniPlayerWebView.setKeepPlayingInBackground(true)
        binding.miniPlayerWebView.onResume()
        runCatching {
            binding.miniPlayerWebView.evaluateJavascript(
                adBlockEngine.buildMiniSetPipModeScript(true),
                null
            )
        }
    }

    fun seekByFromSystemPip(deltaSec: Int) {
        seekBy(deltaSec)
    }

    fun togglePlayPauseFromSystemPip() {
        togglePlayPauseInternal()
    }

    private fun togglePlayPauseInternal() {
        if (!isActive || !isWebViewAlive) return
        runCatching {
            binding.miniPlayerWebView.evaluateJavascript(
                adBlockEngine.buildMiniTogglePlayScript()
            ) { result ->
                val nowPlaying = result == "true"
                userPaused = !nowPlaying
                updatePlayPauseUi(nowPlaying)
                if (nowPlaying) {
                    if (!isInSystemPip) scheduleAutoHideControls()
                } else {
                    mainHandler.removeCallbacks(autoHideControlsRunnable)
                    isBuffering = false
                    updateBufferingUi()
                    saveCurrentProgress(force = true)
                }
                onStateChanged(isActive, isPlaying)
            }
        }
    }

    private fun seekBy(deltaSec: Int) {
        if (!isActive || !isWebViewAlive) return
        val nextSec = (currentTimeSec + deltaSec).coerceAtLeast(0).let { target ->
            if (durationSec > 0) target.coerceAtMost(durationSec) else target
        }
        currentTimeSec = nextSec
        if (durationSec > 0) {
            val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.miniPlayerProgress.progress = permille
        }
        updateTimeUi()
        runCatching {
            binding.miniPlayerWebView.evaluateJavascript(
                adBlockEngine.buildMiniSeekByScript(deltaSec),
                null
            )
        }
        if (isPlaying && !isInSystemPip) scheduleAutoHideControls()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewConfigured() {
        if (isWebViewAlive) return
        val webView = binding.miniPlayerWebView
        isWebViewAlive = true
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(
            webView,
            !repository.appSettings.value.incognitoModeEnabled
        )

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            allowFileAccess = false
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = userAgent
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, isDarkMode())
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    adBlockEngine.buildDocumentStartAdBlockScript(
                        initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                        isMiniPlayer = true
                    ),
                    setOf(
                        "https://m.youtube.com",
                        "https://youtube.com",
                        "https://www.youtube.com",
                        "https://music.youtube.com"
                    )
                )
            }
        }

        webView.addJavascriptInterface(MiniPlayerBridge(this), MiniPlayerBridge.INTERFACE_NAME)
        val transparentPoster = android.graphics.Bitmap.createBitmap(
            1,
            1,
            android.graphics.Bitmap.Config.ARGB_8888
        )
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): android.graphics.Bitmap = transparentPoster

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!isActive || !isWebViewAlive) return
                val currentUrl = view?.url
                if (currentUrl.isNullOrBlank() || currentUrl == "about:blank") return
                if (newProgress >= 10 && !hasInjectedMiniLoad) {
                    hasInjectedMiniLoad = true
                    injectMiniScript()
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (adBlockEngine.shouldBlockRequest(url)) {
                    return adBlockEngine.createResponseForBlockedUrl(url)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != "about:blank") {
                    hasInjectedMiniLoad = false
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!isActive || !isWebViewAlive) return
                if (url.isNullOrBlank() || url == "about:blank") return
                if (!hasInjectedMiniLoad) {
                    hasInjectedMiniLoad = true
                    injectMiniScript()
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                isWebViewAlive = false
                close(animate = false)
                return true
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDragAndTapGestures() {
        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var startTransY = 0f
        var dragging = false

        val touchListener = View.OnTouchListener { view, event ->
            if (isInSystemPip) return@OnTouchListener false
            val card = binding.miniPlayerCard
            val parent = card.parent as? View ?: return@OnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    card.animate().cancel()
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTransX = card.translationX
                    startTransY = card.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > 14f || abs(dy) > 14f)) {
                        dragging = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        val minY = -(parent.height - card.height - dp(128)).coerceAtLeast(0).toFloat()
                        val maxY = dp(4).toFloat()
                        card.translationX = startTransX + dx
                        card.translationY = (startTransY + dy).coerceIn(minY, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        val dx = event.rawX - downRawX
                        val parentW = parent.width.coerceAtLeast(card.width + 1)
                        val cardRightEdgeX = 0f
                        val cardLeftEdgeX = -(parentW - card.width - dp(24)).coerceAtLeast(0).toFloat()
                        val currentCenter = card.left + card.translationX + card.width / 2f

                        // Dismiss cleanly if dragged far off left or right edge
                        val dismissThreshold = card.width * 0.55f
                        if (card.translationX > dismissThreshold ||
                            card.translationX < cardLeftEdgeX - dismissThreshold
                        ) {
                            saveCurrentProgress(force = true)
                            val targetX = if (dx >= 0f) parentW.toFloat() else -parentW.toFloat()
                            card.animate()
                                .translationX(targetX)
                                .alpha(0f)
                                .setDuration(180L)
                                .withEndAction {
                                    card.translationX = 0f
                                    card.translationY = 0f
                                    card.alpha = 1f
                                    close(animate = false)
                                }
                                .start()
                        } else {
                            // Snap smoothly to nearest left/right screen edge like YouTube PiP
                            val snapX = if (currentCenter < parentW / 2f) cardLeftEdgeX else cardRightEdgeX
                            card.animate()
                                .translationX(snapX)
                                .setInterpolator(DecelerateInterpolator())
                                .setDuration(200L)
                                .start()
                        }
                        dragging = false
                    } else {
                        // Simple tap toggles translucent floating controls
                        toggleControls()
                    }
                    true
                }
                else -> false
            }
        }
        binding.miniTouchOverlay.setOnTouchListener(touchListener)
    }

    private fun toggleControls() {
        setControlsVisible(!controlsVisible)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        val overlay = binding.miniControlsOverlay
        overlay.animate().cancel()
        if (visible) {
            overlay.alpha = 0f
            overlay.isVisible = true
            overlay.animate().alpha(1f).setDuration(120L).start()
            updateTimeUi()
            if (isPlaying) {
                scheduleAutoHideControls()
            }
        } else {
            overlay.animate()
                .alpha(0f)
                .setDuration(140L)
                .withEndAction {
                    if (!controlsVisible) overlay.isVisible = false
                }
                .start()
        }
        updateBufferingUi()
    }

    private fun scheduleAutoHideControls() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        mainHandler.postDelayed(autoHideControlsRunnable, 3000L)
    }

    fun show(videoUrl: String, startSeconds: Int, startHandoffMuted: Boolean = false) {
        if (activity.isFinishing || activity.isDestroyed) return
        val videoId = YoutubeUrlHelper.extractVideoId(videoUrl) ?: return
        ensureWebViewConfigured()
        val watchUrl = YoutubeUrlHelper.buildWatchUrl(videoId)

        activeSessionId++
        hasInjectedMiniLoad = false
        pendingHandoffMuted = startHandoffMuted
        activeVideoId = videoId
        activeVideoUrl = watchUrl
        pendingStartSeconds = startSeconds.coerceAtLeast(0)
        currentTimeSec = pendingStartSeconds
        durationSec = 0
        lastProgressSaveAtMs = 0L
        userPaused = false
        isMuted = false
        isBuffering = true
        isActive = true

        // Keep renderer priority important and start fetching immediately before card animation
        binding.miniPlayerWebView.setKeepPlayingInBackground(true)
        binding.miniPlayerWebView.onResume()
        val loadUrl = if (pendingStartSeconds > 1) {
            "$watchUrl&t=${pendingStartSeconds}s"
        } else {
            watchUrl
        }
        binding.miniPlayerWebView.loadUrl(loadUrl)

        applyFloatingCardLayout()
        binding.miniPlayerProgress.progress = 0
        binding.miniPlayerWebView.alpha = 1f
        binding.ivMiniThumbnail.animate().cancel()
        binding.ivMiniThumbnail.alpha = 1f
        binding.ivMiniThumbnail.isVisible = true
        binding.ivMiniThumbnail.load(YoutubeUrlHelper.buildThumbnailUrl(videoId)) {
            crossfade(false)
            placeholder(R.drawable.bg_thumbnail_placeholder)
            error(R.drawable.bg_thumbnail_placeholder)
        }
        updatePlayPauseUi(true)
        updateMuteUi(false)
        updateBufferingUi()
        updateTimeUi()
        setControlsVisible(false)

        val card = binding.miniPlayerCard
        card.animate().cancel()
        card.translationX = 0f
        card.translationY = 0f
        card.alpha = 1f
        if (!isHiddenByChrome) {
            card.scaleX = 0.88f
            card.scaleY = 0.88f
            card.alpha = 0f
            card.isVisible = true
            card.animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setInterpolator(DecelerateInterpolator())
                .setDuration(160L)
                .start()
        }

        onStateChanged(true, true)
    }

    fun completeHandoff(syncSeconds: Int = -1) {
        pendingHandoffMuted = false
        if (!isActive || !isWebViewAlive) return
        runCatching {
            binding.miniPlayerWebView.evaluateJavascript(
                adBlockEngine.buildMiniCompleteHandoffScript(syncSeconds),
                null
            )
        }
    }

    fun expand() {
        if (!isActive || isInSystemPip) return
        saveCurrentProgress(force = true)
        val url = activeVideoUrl
        val resumeSec = currentTimeSec
        close(animate = false)
        if (url.isNotBlank()) {
            onExpandVideo(url, resumeSec)
        }
    }

    fun close(animate: Boolean) {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        if (isActive) {
            saveCurrentProgress(force = true)
        }
        val wasActive = isActive
        activeSessionId++
        hasInjectedMiniLoad = false
        pendingHandoffMuted = false
        isActive = false
        isPlaying = false
        isInSystemPip = false
        isBuffering = false
        isMuted = false
        controlsVisible = false
        userPaused = false
        activeVideoId = null
        activeVideoUrl = ""
        currentTimeSec = 0
        durationSec = 0

        updateBufferingUi()
        applyFloatingCardLayout()

        if (isWebViewAlive) {
            binding.miniPlayerWebView.setKeepPlayingInBackground(false)
            runCatching {
                binding.miniPlayerWebView.evaluateJavascript(
                    """
                    window.__tlMiniClosed = true;
                    window.__tlMiniAllowPause = true;
                    window.__tlMiniUserPaused = true;
                    if (window.__tlMiniInterval) {
                      clearInterval(window.__tlMiniInterval);
                      window.__tlMiniInterval = null;
                    }
                    document.querySelectorAll('video').forEach(v => {
                      try {
                        if (typeof window.__tlOrigMediaPause === 'function') window.__tlOrigMediaPause.call(v);
                        else v.pause();
                        v.removeAttribute('src');
                        v.load();
                      } catch (_) {}
                    });
                    """.trimIndent(),
                    null
                )
                binding.miniPlayerWebView.stopLoading()
                binding.miniPlayerWebView.loadUrl("about:blank")
            }
        }

        val card = binding.miniPlayerCard
        card.animate().cancel()
        if (animate && card.isVisible) {
            card.animate()
                .scaleX(0.85f)
                .scaleY(0.85f)
                .alpha(0f)
                .setDuration(150L)
                .withEndAction {
                    card.isVisible = false
                    card.scaleX = 1f
                    card.scaleY = 1f
                    card.translationX = 0f
                    card.translationY = 0f
                    card.alpha = 1f
                }
                .start()
        } else {
            card.isVisible = false
            card.scaleX = 1f
            card.scaleY = 1f
            card.translationX = 0f
            card.translationY = 0f
            card.alpha = 1f
        }

        if (wasActive) {
            onStateChanged(false, false)
        }
    }

    fun setSystemPipMode(enabled: Boolean) {
        if (!isActive) return
        isInSystemPip = enabled
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        val card = binding.miniPlayerCard
        if (enabled) {
            isHiddenByChrome = false
            controlsVisible = false
            card.isVisible = true
            card.translationX = 0f
            card.translationY = 0f
            card.radius = 0f
            card.strokeWidth = 0
            card.cardElevation = 0f
            val lp = card.layoutParams as? ConstraintLayout.LayoutParams
            if (lp != null) {
                lp.width = 0
                lp.height = 0
                lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
                lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                lp.setMargins(0, 0, 0, 0)
                card.layoutParams = lp
            }
            binding.miniVideoContainer.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // Keep miniPlayerWebView fixed at 320x180dp and scale cleanly on layout so Chromium never reflows or pauses!
            ensureWebViewBaseDimensions()
            if (binding.miniVideoContainer.width > 0 && binding.miniVideoContainer.height > 0) {
                updateWebViewScale(binding.miniVideoContainer.width, binding.miniVideoContainer.height)
            }
            binding.miniPlayerWebView.alpha = 1f
            if (!isBuffering) {
                binding.ivMiniThumbnail.isVisible = false
            }
            binding.miniControlsOverlay.isVisible = false
            binding.miniTouchOverlay.isVisible = false
            binding.miniPlayerProgress.isVisible = true
            updateBufferingUi()
            if (isWebViewAlive) {
                binding.miniPlayerWebView.onResume()
                runCatching {
                    binding.miniPlayerWebView.evaluateJavascript(
                        adBlockEngine.buildMiniSetPipModeScript(true),
                        null
                    )
                }
            }
        } else {
            if (isWebViewAlive) {
                runCatching {
                    binding.miniPlayerWebView.evaluateJavascript(
                        adBlockEngine.buildMiniSetPipModeScript(false),
                        null
                    )
                }
            }
            applyFloatingCardLayout()
            card.isVisible = isActive && !isHiddenByChrome
            updateBufferingUi()
        }
    }

    private fun ensureWebViewBaseDimensions() {
        val wPx = dp(320)
        val hPx = dp(180)
        val wLp = binding.miniPlayerWebView.layoutParams
        if (wLp.width != wPx || wLp.height != hPx) {
            wLp.width = wPx
            wLp.height = hPx
            binding.miniPlayerWebView.layoutParams = wLp
        }
        binding.miniPlayerWebView.pivotX = 0f
        binding.miniPlayerWebView.pivotY = 0f
    }

    private fun updateWebViewScale(containerWidthPx: Int, containerHeightPx: Int) {
        val baseW = dp(320).toFloat().coerceAtLeast(1f)
        val baseH = dp(180).toFloat().coerceAtLeast(1f)
        binding.miniPlayerWebView.pivotX = 0f
        binding.miniPlayerWebView.pivotY = 0f
        binding.miniPlayerWebView.scaleX = containerWidthPx / baseW
        binding.miniPlayerWebView.scaleY = containerHeightPx / baseH
    }

    private fun applyFloatingCardLayout() {
        val card = binding.miniPlayerCard
        val parentWidth = (card.parent as? View)?.width ?: 0
        val desiredDp = if (isLargeMode) 292 else 232
        val targetWidthPx = if (parentWidth > dp(160)) {
            dp(desiredDp).coerceAtMost(parentWidth - dp(24))
        } else {
            dp(desiredDp)
        }
        val targetHeightPx = (targetWidthPx * 9f / 16f).toInt().coerceAtLeast(dp(110))

        card.radius = 14f * density
        card.strokeWidth = dp(1)
        card.cardElevation = 16f * density
        val lp = card.layoutParams as? ConstraintLayout.LayoutParams
        if (lp != null) {
            lp.width = targetWidthPx
            lp.height = targetHeightPx
            lp.topToTop = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToTop = R.id.navDivider
            lp.startToStart = ConstraintLayout.LayoutParams.UNSET
            lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            lp.setMargins(0, 0, dp(12), dp(12))
            card.layoutParams = lp
        }
        binding.miniVideoContainer.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        ensureWebViewBaseDimensions()
        updateWebViewScale(targetWidthPx, targetHeightPx)
        binding.miniPlayerWebView.alpha = 1f
        binding.miniTouchOverlay.isVisible = true
        binding.miniPlayerProgress.isVisible = true
        binding.miniControlsOverlay.isVisible = controlsVisible
    }

    private fun clampCardWithinParent() {
        val card = binding.miniPlayerCard
        val parent = card.parent as? View ?: return
        card.post {
            val parentW = parent.width
            val cardW = card.width
            if (parentW <= 0 || cardW <= 0) return@post
            val minX = -(parentW - cardW - dp(24)).coerceAtLeast(0).toFloat()
            val clampedX = card.translationX.coerceIn(minX, 0f)
            val snapX = if (clampedX < minX / 2f) minX else 0f
            card.animate()
                .translationX(snapX)
                .setInterpolator(DecelerateInterpolator())
                .setDuration(150L)
                .start()
        }
    }

    fun setHiddenByChrome(hidden: Boolean) {
        isHiddenByChrome = hidden
        binding.miniPlayerCard.isVisible = isActive && !hidden
    }

    fun syncSettings() {
        if (!isActive || !isWebViewAlive) return
        val settings = repository.appSettings.value
        CookieManager.getInstance().setAcceptThirdPartyCookies(
            binding.miniPlayerWebView,
            !settings.incognitoModeEnabled
        )
        val speed = settings.defaultPlaybackSpeed.coerceIn(0.25f, 2.0f)
        val script = """
            window.__tlMiniAdBlock = ${settings.adBlockEnabled};
            window.__tlMiniSpeed = $speed;
            window.__tlMiniLoop = ${settings.loopVideoEnabled};
            const v = document.querySelector('#movie_player video.html5-main-video') || document.querySelector('video');
            if (v) {
              try { v.playbackRate = $speed; } catch (_) {}
              v.loop = ${settings.loopVideoEnabled};
            }
        """.trimIndent()
        runCatching { binding.miniPlayerWebView.evaluateJavascript(script, null) }
    }

    fun onPause(keepAliveForPip: Boolean) {
        if (isActive) saveCurrentProgress(force = true)
        val protectForPip = keepAliveForPip || isInSystemPip ||
            (isActive && !userPaused && repository.appSettings.value.autoPipEnabled)
        if (protectForPip) {
            notifyEnteringPip()
        } else if (isWebViewAlive) {
            binding.miniPlayerWebView.onPause()
        }
    }

    fun forcePause() {
        if (isActive) saveCurrentProgress(force = true)
        if (isWebViewAlive && !isInSystemPip) {
            binding.miniPlayerWebView.onPause()
        }
    }

    fun onResume() {
        if (isWebViewAlive && isActive) {
            binding.miniPlayerWebView.onResume()
            if (!userPaused) {
                runCatching {
                    binding.miniPlayerWebView.evaluateJavascript(
                        adBlockEngine.buildMiniSetPipModeScript(isInSystemPip),
                        null
                    )
                }
            }
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        if (isActive) saveCurrentProgress(force = true)
        if (isWebViewAlive) {
            isWebViewAlive = false
            binding.miniPlayerWebView.setKeepPlayingInBackground(false)
            runCatching {
                binding.miniPlayerWebView.apply {
                    stopLoading()
                    removeJavascriptInterface(MiniPlayerBridge.INTERFACE_NAME)
                    destroy()
                }
            }
        }
    }

    private fun saveCurrentProgress(force: Boolean) {
        val url = activeVideoUrl
        if (url.isBlank() || currentTimeSec < 1) return
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressSaveAtMs < 4000L) return
        lastProgressSaveAtMs = now
        onSaveProgress(url, currentTimeSec, durationSec)
    }

    private fun injectMiniScript() {
        val script = adBlockEngine.buildMiniPlayerInjectionScript(
            startSeconds = pendingStartSeconds,
            settings = repository.appSettings.value,
            startHandoffMuted = pendingHandoffMuted
        )
        runCatching { binding.miniPlayerWebView.evaluateJavascript(script, null) }
    }

    private fun updatePlayPauseUi(playing: Boolean) {
        isPlaying = playing
        binding.btnMiniPlayPause.setImageResource(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow
        )
        binding.btnMiniPlayPause.contentDescription = activity.getString(
            if (playing) R.string.cd_mini_player_pause else R.string.cd_mini_player_play
        )
    }

    private fun updateMuteUi(muted: Boolean) {
        isMuted = muted
        binding.btnMiniMute.setImageResource(
            if (muted) R.drawable.ic_volume_off else R.drawable.ic_volume_up
        )
        binding.btnMiniMute.contentDescription = activity.getString(
            if (muted) R.string.cd_mini_player_unmute else R.string.cd_mini_player_mute
        )
    }

    private fun updateBufferingUi() {
        binding.miniBufferingSpinner.isVisible =
            isActive && isBuffering && !controlsVisible
    }

    private fun updateTimeUi() {
        if (durationSec <= 0) {
            binding.tvMiniTime.isVisible = false
            return
        }
        binding.tvMiniTime.isVisible = true
        binding.tvMiniTime.text = "${formatDuration(currentTimeSec)} / ${formatDuration(durationSec)}"
    }

    private fun formatDuration(sec: Int): String {
        val total = sec.coerceAtLeast(0)
        val hours = total / 3600
        val mins = (total % 3600) / 60
        val secs = total % 60
        return if (hours > 0) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%d:%02d", mins, secs)
        }
    }

    override fun onMiniStateChanged(
        isPlaying: Boolean,
        currentTimeSec: Int,
        durationSec: Int,
        isBuffering: Boolean,
        isMuted: Boolean
    ) {
        if (!isActive) return
        val changed = this.isPlaying != isPlaying
        val bufferingChanged = this.isBuffering != isBuffering
        val muteChanged = this.isMuted != isMuted
        this.currentTimeSec = currentTimeSec
        this.durationSec = durationSec
        this.isBuffering = isBuffering
        if (durationSec > 0) {
            val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.miniPlayerProgress.progress = permille
        }
        if (controlsVisible) {
            updateTimeUi()
        }
        if (bufferingChanged) {
            updateBufferingUi()
        }
        if (muteChanged) {
            updateMuteUi(isMuted)
        }
        if (isPlaying) {
            saveCurrentProgress(force = false)
        } else if (changed) {
            saveCurrentProgress(force = true)
        }
        if (changed) {
            updatePlayPauseUi(isPlaying)
            onStateChanged(true, isPlaying)
        }
    }

    override fun onMiniVideoReady() {
        if (!isActive) return
        isBuffering = false
        updateBufferingUi()
        onHandoffVideoReady?.invoke()
        if (binding.ivMiniThumbnail.isVisible) {
            binding.ivMiniThumbnail.animate()
                .alpha(0f)
                .setDuration(85L)
                .withEndAction {
                    binding.ivMiniThumbnail.isVisible = false
                    binding.ivMiniThumbnail.alpha = 1f
                }
                .start()
        }
    }

    override fun onMiniAdSkipped() {
        adBlockEngine.recordSkippedAd()
    }

    override fun onMiniExpandRequested() {
        expand()
    }
}
