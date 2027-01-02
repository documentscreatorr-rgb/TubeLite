package com.example.ui.player

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.lifecycleScope
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.R
import com.example.adblock.AdBlockEngine
import com.example.data.repository.LibraryRepository
import com.example.data.repository.NotInterestedProfile
import com.example.databinding.LayoutMiniPlayerBinding
import com.example.web.AppRoute
import com.example.web.WebBridge
import com.example.web.YoutubeUrlHelper
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

enum class WatchPlayerState {
    HIDDEN,
    EXPANDED,
    MINI,
    PIP
}

/**
 * Manages the single persistent Watch / Mini-Player / System PiP WebView inside a morphing
 * container. Switching between Normal Watch, floating Mini-Player, and OS System PiP animates
 * and scales this single WebView without reloading or pausing playback.
 */
class WatchMiniPlayerController(
    private val activity: AppCompatActivity,
    private val rootContainer: View,
    private val navDivider: View,
    private val binding: LayoutMiniPlayerBinding,
    private val adBlockEngine: AdBlockEngine,
    private val repository: LibraryRepository,
    private val userAgent: String,
    private val isDarkMode: () -> Boolean,
    private val subscribedKeysProvider: () -> List<String>,
    private val notInterestedProfileProvider: () -> NotInterestedProfile = { NotInterestedProfile() },
    private val host: Host
) : WebBridge.BridgeListener {

    interface Host {
        fun onWatchStateChanged(state: WatchPlayerState, videoUrl: String, isPlaying: Boolean)
        fun onWatchOpenBrowseUrl(url: String)
        fun onWatchShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
        fun onWatchHideCustomView()
        fun onWatchShareRequested(url: String, title: String)
        fun onWatchDownloadRequested(url: String, title: String, channelName: String)
        fun onWatchSaveRequested(url: String, title: String, channelName: String)
        fun onWatchSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String)
        fun onWatchNotInterestedRequested(url: String, title: String, channelName: String, channelUrl: String) {}
        fun onWatchOpenCardMenuRequested(url: String, title: String, channelName: String, channelUrl: String) {}
        fun onWatchAdSkipped()
        fun onWatchVideoMetaUpdated(url: String, title: String, channelName: String)
        fun onWatchPlaybackProgress(url: String, positionSec: Int, durationSec: Int)
        fun onWatchRendererRecovered()
        fun onWatchProgressBarChanged(progress: Int)
        fun onWatchVideoMenuOpenChanged(isOpen: Boolean) {}
        fun onWatchSimulatedFullscreenChanged(isFullscreen: Boolean) {}
        fun onWatchPlayerControlsVisibilityChanged(visible: Boolean) {}
        fun isFullscreenActive(): Boolean
        fun isLandscapeWatchActive(): Boolean
    }

    val zoomContainer: ZoomableFrameLayout
        get() = binding.watchZoomContainer

    var state: WatchPlayerState = WatchPlayerState.HIDDEN
        private set

    val isActive: Boolean
        get() = state != WatchPlayerState.HIDDEN

    val isExpanded: Boolean
        get() = state == WatchPlayerState.EXPANDED

    val isMini: Boolean
        get() = state == WatchPlayerState.MINI

    var isPlaying: Boolean = false
        private set

    val shouldKeepPlayingInPip: Boolean
        get() = state != WatchPlayerState.HIDDEN && !userPaused

    @Volatile
    var activeVideoId: String? = null
        private set

    var activeVideoUrl: String = ""
        private set

    var activeVideoTitle: String = ""
        private set

    var activeVideoChannel: String = ""
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val autoHideControlsRunnable = Runnable {
        if (state == WatchPlayerState.MINI && isPlaying) {
            setControlsVisible(false)
        }
    }

    private var watchWebView: KeepAliveWebView = binding.watchWebView
    private var stateBeforePip: WatchPlayerState = WatchPlayerState.EXPANDED
    private var isWebViewAlive = false
    private var hasInjectedLoad = false
    private var isLargeMode = false
    private var isSnappedLeft = false
    private var isMuted = false
    private var isBuffering = false
    private var hasVideoFrameReady = false
    private var controlsVisible = false
    private var userPaused = false
    private var isWatchLoadingOverlayShown = false

    private val commitHideOverlayRunnable = Runnable {
        hideWatchLoadingOverlay(animate = true)
    }
    private val safetyHideOverlayRunnable = Runnable {
        hideWatchLoadingOverlay(animate = true)
    }

    private var currentTimeSec = 0
    private var durationSec = 0
    private var pendingExplicitResumeSec = 0
    private var lastAutoResumedVideoId: String? = null
    private var seekRetryRunnable: Runnable? = null

    private var frozenWebW = 0
    private var frozenWebH = 0
    private var videoLogicalW = 1f
    private var lastKnownAboveNavH = 0
    private var lastRestingMiniY = -1f
    private var lastProgressSaveAtMs = 0L
    private var lastNotifyPipAtMs = 0L
    private var ignoreProgressUntilMs = 0L
    private var openedVideoAtMs = 0L
    private var lastManualSeekAtMs = 0L
    private var protectPlaybackUntilMs = 0L
    private var isNativeScrubbing = false
    private var lastSurfaceBgColor: Int = 0
    private var lastAppliedLandscapeWatch: Boolean? = null

    private var morphAnimator: ValueAnimator? = null
    private var isDismissingMini = false
    private var interactiveDragStarted = false
    private var interactiveMorphProgress = 0f
    private var dragStartW = 0
    private var dragStartH = 0
    private var dragEndX = 0f
    private var dragEndY = 0f
    private var dragEndW = 0
    private var dragEndH = 0
    private var portraitBottomInsetPx = 0

    fun updatePortraitBottomInset(insetPx: Int) {
        val next = insetPx.coerceAtLeast(0)
        if (portraitBottomInsetPx == next) return
        portraitBottomInsetPx = next
        if (state == WatchPlayerState.EXPANDED && morphAnimator == null && !interactiveDragStarted) {
            applyExpandedCardLayout(clearTransform = false)
        }
    }

    private val density: Float get() = activity.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).roundToInt()

    @SuppressLint("ClickableViewAccessibility")
    fun setup() {
        navDivider.addOnLayoutChangeListener { _, _, top, _, _, _, _, _, _ ->
            if (navDivider.isVisible && top > rootContainer.paddingTop) {
                lastKnownAboveNavH = top - rootContainer.paddingTop
            }
        }

        binding.miniVideoContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            if (w > 0 && h > 0 && (w != oldRight - oldLeft || h != oldBottom - oldTop)) {
                if (state == WatchPlayerState.PIP) {
                    applyPipScale(w, h)
                } else if (state == WatchPlayerState.MINI && morphAnimator == null) {
                    updateMiniScale(w)
                }
            }
        }

        binding.btnMiniExpand.setOnClickListener {
            if (state != WatchPlayerState.MINI || isDismissingMini || !controlsVisible) return@setOnClickListener
            expand(animate = true)
        }
        binding.btnMiniClose.setOnClickListener {
            if (!isActive || isDismissingMini) return@setOnClickListener
            saveCurrentProgress(force = true)
            close(animate = true)
        }
        binding.btnMiniMute.setOnClickListener {
            if (!isActive || state != WatchPlayerState.MINI || !controlsVisible || !isWebViewAlive) return@setOnClickListener
            safeEvalJs(adBlockEngine.buildWatchToggleMuteScript()) { result ->
                updateMuteUi(result == "true")
                if (isPlaying && state == WatchPlayerState.MINI) scheduleAutoHideControls()
            }
        }
        binding.btnMiniResize.setOnClickListener {
            if (state != WatchPlayerState.MINI || isDismissingMini || !controlsVisible) return@setOnClickListener
            isLargeMode = !isLargeMode
            applyMiniCardRestLayout()
            if (isPlaying) scheduleAutoHideControls()
        }
        binding.btnMiniRewind.setOnClickListener {
            if (state != WatchPlayerState.MINI || isDismissingMini || !controlsVisible) return@setOnClickListener
            seekBy(-10)
        }
        binding.btnMiniForward.setOnClickListener {
            if (state != WatchPlayerState.MINI || isDismissingMini || !controlsVisible) return@setOnClickListener
            seekBy(10)
        }
        binding.btnMiniPlayPause.setOnClickListener {
            if (!isActive || isDismissingMini || (state == WatchPlayerState.MINI && !controlsVisible)) return@setOnClickListener
            togglePlayPause()
        }

        setupMiniDragAndTapGestures()
    }

    fun prewarm() {
        if (!activity.isFinishing && !activity.isDestroyed) {
            ensureWebViewConfigured()
        }
    }

    fun openVideo(
        url: String,
        explicitResumeSec: Int = 0,
        startExpanded: Boolean = true
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        ensureWebViewConfigured()

        val watchUrl = YoutubeUrlHelper.buildWatchUrl(videoId)
        val regionized = YoutubeUrlHelper.applyRegionParam(
            watchUrl,
            repository.appSettings.value.preferredRegionCode
        )

        val sameVideo = videoId == activeVideoId && isActive && !watchWebView.url.isNullOrBlank() &&
            watchWebView.url != "about:blank"

        if (sameVideo) {
            pendingExplicitResumeSec = explicitResumeSec.coerceAtLeast(0)
            if (pendingExplicitResumeSec > 1) {
                lastAutoResumedVideoId = null
                maybeAutoResumeVideo(watchUrl)
            }
            if (startExpanded && state == WatchPlayerState.MINI) {
                expand(animate = true)
            } else if (!startExpanded && state == WatchPlayerState.EXPANDED) {
                minimize(animate = true)
            }
            return
        }

        cancelPendingSeekRetry()
        cancelMorphAnimator()
        openedVideoAtMs = android.os.SystemClock.uptimeMillis()
        lastManualSeekAtMs = 0L
        isNativeScrubbing = false
        ignoreProgressUntilMs = 0L
        isDismissingMini = false
        hasInjectedLoad = false
        lastAppliedLandscapeWatch = null
        watchWebView.alpha = 1f
        activeVideoId = videoId
        activeVideoUrl = watchUrl
        activeVideoTitle = ""
        activeVideoChannel = ""
        pendingExplicitResumeSec = explicitResumeSec.coerceAtLeast(0)
        lastAutoResumedVideoId = null
        currentTimeSec = 0
        durationSec = 0
        userPaused = false
        isMuted = false
        isBuffering = true
        hasVideoFrameReady = false
        isPlaying = true
        host.onWatchVideoMenuOpenChanged(false)
        binding.miniPlayerProgress.progress = 0

        updatePlayPauseUi(true)
        updateMuteUi(false)

        if (startExpanded) {
            when (state) {
                WatchPlayerState.HIDDEN -> {
                    state = WatchPlayerState.EXPANDED
                    applyExpandedCardLayout(clearTransform = true)
                    restoreWebViewMatchParent()
                    showWatchLoadingOverlay()
                    binding.miniPlayerCard.animate().cancel()
                    binding.miniPlayerCard.scaleX = 1f
                    binding.miniPlayerCard.scaleY = 1f
                    binding.miniPlayerCard.translationX = 0f
                    binding.miniPlayerCard.translationY = dp(18).toFloat()
                    binding.miniPlayerCard.alpha = 0.88f
                    binding.miniPlayerCard.isVisible = true
                    binding.miniPlayerCard.animate()
                        .translationY(0f)
                        .alpha(1f)
                        .setInterpolator(DecelerateInterpolator())
                        .setDuration(140L)
                        .start()
                    host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
                }
                WatchPlayerState.MINI -> {
                    expand(animate = true)
                    showWatchLoadingOverlay()
                }
                WatchPlayerState.EXPANDED -> {
                    applyExpandedCardLayout(clearTransform = true)
                    showWatchLoadingOverlay()
                    safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(false))
                    safeEvalJs(adBlockEngine.buildSetPipModeScript(false))
                    safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(host.isLandscapeWatchActive()))
                    host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
                }
                WatchPlayerState.PIP -> {
                    stateBeforePip = WatchPlayerState.EXPANDED
                    hideWatchLoadingOverlay(animate = false)
                    host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
                }
            }
        } else {
            state = WatchPlayerState.MINI
            hideWatchLoadingOverlay(animate = false)
            applyMiniCardRestLayout()
            safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(true))
            host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
        }

        watchWebView.setKeepPlayingInBackground(true)
        watchWebView.onResume()
        val urlToLoad = if (pendingExplicitResumeSec > 1) {
            "$regionized&t=${pendingExplicitResumeSec}s"
        } else {
            regionized
        }
        watchWebView.loadUrl(urlToLoad)
    }

    fun minimize(animate: Boolean = true) {
        if (state != WatchPlayerState.EXPANDED) return
        binding.watchZoomContainer.cancelActiveGesture()
        saveCurrentProgress(force = true)
        cancelMorphAnimator()
        setControlsVisible(false)
        hideWatchLoadingOverlay(animate = false)

        val parentW = availableParentW()
        val aboveNavH = availableAboveNavH()
        val curW = binding.miniPlayerCard.width.takeIf { it > 0 } ?: parentW
        val curH = binding.miniPlayerCard.height.takeIf { it > 0 } ?: availableFullH()

        freezeWebViewDimensions(curW, curH)
        watchWebView.setKeepPlayingInBackground(true)
        watchWebView.onResume()
        exitSimulatedFullscreen()
        safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(true))
        if (lastAppliedLandscapeWatch == true || host.isLandscapeWatchActive()) {
            lastAppliedLandscapeWatch = false
            safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(false))
        }

        state = WatchPlayerState.MINI
        updateSurfaceBackgroundForState()
        host.onWatchVideoMenuOpenChanged(false)
        host.onWatchStateChanged(state, activeVideoUrl, isPlaying)

        val (targetW, targetH, targetX, targetY) = computeMiniTargetRect(parentW, aboveNavH)
        binding.miniTouchOverlay.isVisible = true
        binding.miniControlsOverlay.isVisible = false
        binding.miniPlayerProgress.isVisible = true
        updateBufferingUi()

        if (!animate || curW <= 0 || curH <= 0) {
            applyMiniCardRestLayout()
            return
        }

        startMorphAnimation(
            fromProgress = 0f,
            toProgress = 1f,
            startX = binding.miniPlayerCard.translationX,
            startY = binding.miniPlayerCard.translationY,
            startW = curW,
            startH = curH,
            endX = targetX,
            endY = targetY,
            endW = targetW,
            endH = targetH,
            startR = 0f,
            endR = 14f * density,
            durationMs = 260L
        ) {
            if (state == WatchPlayerState.MINI) {
                applyMiniCardRestLayout()
            }
        }
    }

    fun expand(animate: Boolean = true) {
        if (state != WatchPlayerState.MINI) return
        cancelMorphAnimator()
        setControlsVisible(false)

        val card = binding.miniPlayerCard
        val parentW = availableParentW()
        val fullH = availableFullHForExpand()
        val startW = card.width.takeIf { it > 0 } ?: computeMiniTargetRect(parentW, availableAboveNavH()).width
        val startH = card.height.takeIf { it > 0 } ?: (startW * 9f / 16f).roundToInt()
        val startX = card.translationX
        val startY = card.translationY

        if (frozenWebW <= 0 || frozenWebH <= 0) {
            freezeWebViewDimensions(parentW, fullH)
        }

        state = WatchPlayerState.EXPANDED
        updateSurfaceBackgroundForState()
        binding.miniTouchOverlay.isVisible = false
        binding.miniControlsOverlay.isVisible = false
        binding.miniPlayerProgress.isVisible = false
        binding.miniBufferingSpinner.isVisible = false
        host.onWatchStateChanged(state, activeVideoUrl, isPlaying)

        if (!animate) {
            safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(false))
            applyExpandedCardLayout(clearTransform = true)
            restoreWebViewMatchParent()
            return
        }

        startMorphAnimation(
            fromProgress = 1f,
            toProgress = 0f,
            startX = 0f,
            startY = 0f,
            startW = parentW,
            startH = fullH,
            endX = startX,
            endY = startY,
            endW = startW,
            endH = startH,
            startR = 0f,
            endR = 14f * density,
            durationMs = 260L
        ) {
            if (state == WatchPlayerState.EXPANDED) {
                safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(false))
                applyExpandedCardLayout(clearTransform = true)
                restoreWebViewMatchParent()
                val landscapeWatch = host.isLandscapeWatchActive()
                lastAppliedLandscapeWatch = landscapeWatch
                if (landscapeWatch) {
                    safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(true))
                }
            }
        }
    }

    fun startInteractivePortraitMinimize() {
        if (state != WatchPlayerState.EXPANDED || host.isLandscapeWatchActive() || host.isFullscreenActive()) {
            interactiveDragStarted = false
            return
        }
        cancelMorphAnimator()
        interactiveDragStarted = true
        interactiveMorphProgress = 0f

        val parentW = availableParentW()
        val aboveNavH = availableAboveNavH()
        dragStartW = binding.miniPlayerCard.width.takeIf { it > 0 } ?: parentW
        dragStartH = binding.miniPlayerCard.height.takeIf { it > 0 } ?: aboveNavH
        freezeWebViewDimensions(dragStartW, dragStartH)

        val rect = computeMiniTargetRect(parentW, aboveNavH)
        dragEndW = rect.width
        dragEndH = rect.height
        dragEndX = rect.x
        dragEndY = rect.y

        safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(true))
        binding.miniPlayerProgress.isVisible = true
    }

    fun updateInteractivePortraitMinimize(totalDyPx: Float) {
        if (!interactiveDragStarted || state != WatchPlayerState.EXPANDED) return
        val threshold = (availableAboveNavH() * 0.44f).coerceAtLeast(dp(180).toFloat())
        val progress = (totalDyPx / threshold).coerceIn(0f, 0.88f)
        interactiveMorphProgress = progress
        applyMorphFrame(
            progress = progress,
            startX = 0f,
            startY = 0f,
            startW = dragStartW,
            startH = dragStartH,
            endX = dragEndX,
            endY = dragEndY,
            endW = dragEndW,
            endH = dragEndH,
            startR = 0f,
            endR = 14f * density
        )
    }

    fun finishInteractivePortraitMinimize(totalDyPx: Float, velocityY: Float) {
        if (!interactiveDragStarted) return
        interactiveDragStarted = false
        val commit = state == WatchPlayerState.EXPANDED && (totalDyPx > dp(88) || velocityY > 700f)
        if (commit) {
            state = WatchPlayerState.MINI
            binding.miniTouchOverlay.isVisible = true
            binding.miniControlsOverlay.isVisible = false
            binding.miniPlayerProgress.isVisible = true
            host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
            startMorphAnimation(
                fromProgress = interactiveMorphProgress,
                toProgress = 1f,
                startX = 0f,
                startY = 0f,
                startW = dragStartW,
                startH = dragStartH,
                endX = dragEndX,
                endY = dragEndY,
                endW = dragEndW,
                endH = dragEndH,
                startR = 0f,
                endR = 14f * density,
                durationMs = 190L
            ) {
                if (state == WatchPlayerState.MINI) {
                    applyMiniCardRestLayout()
                }
            }
        } else {
            startMorphAnimation(
                fromProgress = interactiveMorphProgress,
                toProgress = 0f,
                startX = 0f,
                startY = 0f,
                startW = dragStartW,
                startH = dragStartH,
                endX = dragEndX,
                endY = dragEndY,
                endW = dragEndW,
                endH = dragEndH,
                startR = 0f,
                endR = 14f * density,
                durationMs = 180L
            ) {
                if (state == WatchPlayerState.EXPANDED) {
                    safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(false))
                    binding.miniPlayerProgress.isVisible = false
                    applyExpandedCardLayout(clearTransform = true)
                    restoreWebViewMatchParent()
                }
            }
        }
    }

    fun close(animate: Boolean) {
        binding.watchZoomContainer.cancelActiveGesture()
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        hideWatchLoadingOverlay(animate = false)
        cancelPendingSeekRetry()
        cancelMorphAnimator()
        interactiveDragStarted = false
        isDismissingMini = false
        lastAppliedLandscapeWatch = null
        watchWebView.alpha = 1f

        if (isActive) {
            saveCurrentProgress(force = true)
        }
        val wasActive = isActive
        state = WatchPlayerState.HIDDEN
        stateBeforePip = WatchPlayerState.EXPANDED
        isPlaying = false
        isBuffering = false
        hasVideoFrameReady = false
        isMuted = false
        controlsVisible = false
        userPaused = false
        activeVideoId = null
        activeVideoUrl = ""
        activeVideoTitle = ""
        activeVideoChannel = ""
        currentTimeSec = 0
        durationSec = 0
        frozenWebW = 0
        frozenWebH = 0
        lastRestingMiniY = -1f

        binding.miniTouchOverlay.isVisible = false
        binding.miniControlsOverlay.animate().cancel()
        binding.miniControlsOverlay.isVisible = false
        binding.miniControlsOverlay.alpha = 1f
        binding.miniBufferingSpinner.isVisible = false
        binding.miniPlayerProgress.isVisible = false

        if (isWebViewAlive) {
            watchWebView.setKeepPlayingInBackground(false)
            safeEvalJs(adBlockEngine.buildStopWatchPlaybackScript())
            runCatching {
                watchWebView.stopLoading()
                watchWebView.loadUrl("about:blank")
                watchWebView.onPause()
            }
        }

        val card = binding.miniPlayerCard
        card.animate().cancel()
        card.animate().setListener(null)
        if (animate && card.isVisible) {
            card.animate()
                .scaleX(0.86f)
                .scaleY(0.86f)
                .alpha(0f)
                .setDuration(140L)
                .setListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        card.animate().setListener(null)
                        if (state == WatchPlayerState.HIDDEN) {
                            card.isVisible = false
                            card.scaleX = 1f
                            card.scaleY = 1f
                            card.alpha = 1f
                            card.translationX = 0f
                            card.translationY = 0f
                            restoreWebViewMatchParent()
                        }
                    }

                    override fun onAnimationCancel(animation: Animator) {
                        card.animate().setListener(null)
                        if (state == WatchPlayerState.HIDDEN) {
                            card.isVisible = false
                            card.scaleX = 1f
                            card.scaleY = 1f
                            card.alpha = 1f
                            card.translationX = 0f
                            card.translationY = 0f
                            restoreWebViewMatchParent()
                        }
                    }
                })
                .start()
        } else {
            card.isVisible = false
            card.scaleX = 1f
            card.scaleY = 1f
            card.alpha = 1f
            card.translationX = 0f
            card.translationY = 0f
            restoreWebViewMatchParent()
        }

        if (wasActive) {
            host.onWatchVideoMenuOpenChanged(false)
            host.onWatchStateChanged(WatchPlayerState.HIDDEN, "", false)
        }
    }

    fun setSystemPipMode(enabled: Boolean) {
        if (!isActive) return
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        cancelMorphAnimator()
        interactiveDragStarted = false

        if (enabled) {
            if (state != WatchPlayerState.PIP) {
                stateBeforePip = state
            }
            if (frozenWebW <= 0 || frozenWebH <= 0 || state == WatchPlayerState.EXPANDED) {
                freezeWebViewDimensions(
                    binding.watchZoomContainer.width.takeIf { it > 0 } ?: availableParentW(),
                    binding.watchZoomContainer.height.takeIf { it > 0 } ?: availableFullH()
                )
            }
            state = WatchPlayerState.PIP
            hideWatchLoadingOverlay(animate = false)
            updateSurfaceBackgroundForState()
            controlsVisible = false
            binding.miniTouchOverlay.isVisible = false
            binding.miniControlsOverlay.isVisible = false
            binding.miniPlayerProgress.isVisible = true

            val card = binding.miniPlayerCard
            card.animate().cancel()
            card.isVisible = true
            card.translationX = 0f
            card.translationY = 0f
            card.scaleX = 1f
            card.scaleY = 1f
            card.alpha = 1f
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
            val cw = binding.miniVideoContainer.width
            val ch = binding.miniVideoContainer.height
            if (cw > 0 && ch > 0) {
                applyPipScale(cw, ch)
            }
            if (isWebViewAlive) {
                watchWebView.setKeepPlayingInBackground(true)
                watchWebView.onResume()
                safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
            }
            updateBufferingUi()
            host.onWatchVideoMenuOpenChanged(false)
            host.onWatchStateChanged(WatchPlayerState.PIP, activeVideoUrl, isPlaying)
        } else {
            if (isWebViewAlive) {
                safeEvalJs(adBlockEngine.buildSetPipModeScript(false))
            }
            if (stateBeforePip == WatchPlayerState.MINI) {
                state = WatchPlayerState.MINI
                safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(true))
                applyMiniCardRestLayout()
                updateBufferingUi()
            } else {
                state = WatchPlayerState.EXPANDED
                safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(false))
                binding.miniTouchOverlay.isVisible = false
                binding.miniControlsOverlay.isVisible = false
                binding.miniPlayerProgress.isVisible = false
                binding.miniBufferingSpinner.isVisible = false
                applyExpandedCardLayout(clearTransform = true)
                restoreWebViewMatchParent()
            }
            host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
        }
    }

    fun updateExpandedBoundsForOrientation(forceWebResize: Boolean = false) {
        if (state == WatchPlayerState.EXPANDED && morphAnimator == null && !interactiveDragStarted) {
            applyExpandedCardLayout(clearTransform = true)
            restoreWebViewMatchParent()
            if (isWatchLoadingOverlayShown) {
                syncLoadingOverlaySurface()
            }
            val landscapeWatch = host.isLandscapeWatchActive()
            if (forceWebResize || lastAppliedLandscapeWatch != landscapeWatch) {
                lastAppliedLandscapeWatch = landscapeWatch
                safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(landscapeWatch))
            }
        } else if (state == WatchPlayerState.MINI && morphAnimator == null) {
            binding.miniPlayerCard.post {
                if (state == WatchPlayerState.MINI) {
                    applyMiniCardRestLayout()
                }
            }
        }
    }

    fun setScreenLocked(locked: Boolean) {
        if (isWebViewAlive) {
            safeEvalJs(adBlockEngine.buildSetScreenLockedScript(locked))
        }
    }

    fun notifyEnteringPip() {
        if (!isActive || !isWebViewAlive || userPaused) return
        val now = System.currentTimeMillis()
        if (now - lastNotifyPipAtMs < 300L) return
        lastNotifyPipAtMs = now
        watchWebView.setKeepPlayingInBackground(true)
        watchWebView.onResume()
        safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
    }

    fun protectPlaybackForAction(durationMs: Long = 9500L) {
        if (!isActive || !isWebViewAlive || userPaused) return
        val until = android.os.SystemClock.uptimeMillis() + durationMs.coerceIn(1000L, 20000L)
        if (until > protectPlaybackUntilMs) {
            protectPlaybackUntilMs = until
        }
        watchWebView.setKeepPlayingInBackground(true)
        watchWebView.onResume()
        safeEvalJs(adBlockEngine.buildProtectWatchPlaybackScript(durationMs))
    }

    fun togglePlayPause() {
        if (!isActive || !isWebViewAlive) return
        safeEvalJs(adBlockEngine.buildMainTogglePlayScript()) { res ->
            val nowPlaying = res == "true"
            userPaused = !nowPlaying
            if (!nowPlaying) {
                protectPlaybackUntilMs = 0L
            }
            updatePlayPauseUi(nowPlaying)
            if (nowPlaying) {
                if (state == WatchPlayerState.MINI) scheduleAutoHideControls()
            } else {
                mainHandler.removeCallbacks(autoHideControlsRunnable)
                isBuffering = false
                updateBufferingUi()
                saveCurrentProgress(force = true)
            }
            host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
        }
    }

    private fun clampSafeSeekTarget(targetSec: Int): Int {
        val safeMax = when {
            durationSec > 4 -> durationSec - 2
            durationSec > 1 -> durationSec - 1
            else -> Int.MAX_VALUE
        }
        return targetSec.coerceIn(0, safeMax)
    }

    fun seekBy(deltaSec: Int) {
        if (!isActive || !isWebViewAlive) return
        lastManualSeekAtMs = android.os.SystemClock.uptimeMillis()
        cancelPendingSeekRetry()
        val nextSec = clampSafeSeekTarget(currentTimeSec + deltaSec)
        currentTimeSec = nextSec
        if (durationSec > 0) {
            val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.miniPlayerProgress.progress = permille
        }
        updateTimeUi()
        safeEvalJs(adBlockEngine.buildMainSeekByScript(deltaSec))
        if (isPlaying && state == WatchPlayerState.MINI) scheduleAutoHideControls()
    }

    fun getCurrentTimeSec(): Int = currentTimeSec

    fun getDurationSec(): Int = durationSec

    fun queryLiveVideoTimes(callback: (Int, Int) -> Unit) {
        if (!isActive || !isWebViewAlive) {
            callback(currentTimeSec, durationSec)
            return
        }
        safeEvalJs(adBlockEngine.buildGetVideoTimeStateScript()) { raw ->
            val parts = raw?.trim()?.trim('"')?.split("|")
            val cur = parts?.getOrNull(0)?.toIntOrNull() ?: currentTimeSec
            val dur = parts?.getOrNull(1)?.toIntOrNull() ?: durationSec
            if (dur > 0) durationSec = dur
            currentTimeSec = cur.coerceAtLeast(0)
            callback(currentTimeSec, durationSec)
        }
    }

    fun seekToAbsolute(targetSec: Int) {
        if (!isActive || !isWebViewAlive) return
        lastManualSeekAtMs = android.os.SystemClock.uptimeMillis()
        cancelPendingSeekRetry()
        val clamped = clampSafeSeekTarget(targetSec)
        currentTimeSec = clamped
        if (durationSec > 0) {
            val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.miniPlayerProgress.progress = permille
            host.onWatchProgressBarChanged(permille)
        }
        updateTimeUi()
        safeEvalJs(adBlockEngine.buildSeekAbsoluteScript(clamped))
        if (isPlaying && state == WatchPlayerState.MINI) scheduleAutoHideControls()
    }

    fun beginNativeScrub(callback: (Int, Int) -> Unit) {
        lastManualSeekAtMs = android.os.SystemClock.uptimeMillis()
        cancelPendingSeekRetry()
        isNativeScrubbing = true
        if (!isActive || !isWebViewAlive) {
            callback(currentTimeSec, durationSec)
            return
        }
        safeEvalJs(adBlockEngine.buildBeginNativeScrubScript()) { raw ->
            val parts = raw?.trim()?.trim('"')?.split("|")
            val cur = parts?.getOrNull(0)?.toIntOrNull() ?: currentTimeSec
            val dur = parts?.getOrNull(1)?.toIntOrNull() ?: durationSec
            if (dur > 0) durationSec = dur
            currentTimeSec = cur.coerceAtLeast(0)
            callback(currentTimeSec, durationSec)
        }
    }

    fun previewNativeScrub(targetSec: Int) {
        if (!isActive || !isWebViewAlive) return
        val clamped = clampSafeSeekTarget(targetSec)
        currentTimeSec = clamped
        if (durationSec > 0) {
            val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.miniPlayerProgress.progress = permille
            host.onWatchProgressBarChanged(permille)
        }
        updateTimeUi()
        safeEvalJs(adBlockEngine.buildPreviewNativeScrubScript(clamped))
    }

    fun endNativeScrub(targetSec: Int?) {
        isNativeScrubbing = false
        if (!isActive || !isWebViewAlive) return
        val clamped = targetSec?.let { clampSafeSeekTarget(it) }
        if (clamped != null) {
            lastManualSeekAtMs = android.os.SystemClock.uptimeMillis()
            cancelPendingSeekRetry()
            ignoreProgressUntilMs = lastManualSeekAtMs + 500L
            currentTimeSec = clamped
            if (durationSec > 0) {
                val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
                binding.miniPlayerProgress.progress = permille
                host.onWatchProgressBarChanged(permille)
            }
            updateTimeUi()
        }
        safeEvalJs(adBlockEngine.buildEndNativeScrubScript(clamped))
        if (isPlaying && state == WatchPlayerState.MINI) scheduleAutoHideControls()
    }

    fun applyZoomToWeb(scale: Float, panNormX: Float, panNormY: Float, animated: Boolean) {
        safeEvalJs(adBlockEngine.buildSetVideoZoomScript(scale, panNormX, panNormY, animated))
    }

    fun queryZoomFillScale(callback: (Float) -> Unit) {
        safeEvalJs(adBlockEngine.buildQueryZoomFillScaleScript()) { raw ->
            val cleaned = raw?.trim()?.trim('"')
            callback(cleaned?.toFloatOrNull() ?: 1.25f)
        }
    }

    fun syncSettings() {
        if (!isWebViewAlive) return
        val cm = CookieManager.getInstance()
        cm.setAcceptThirdPartyCookies(
            watchWebView,
            !repository.appSettings.value.incognitoModeEnabled
        )
        syncYoutubeThemeCookie(cm, isDarkMode())
        safeEvalJs(adBlockEngine.buildSyncSettingsScript(repository.appSettings.value))
        syncSubscriptions()
        syncNotInterestedProfile()
    }

    fun exitSimulatedFullscreen() {
        if (!isWebViewAlive) return
        safeEvalJs("if (typeof window.__tlExitSimulatedFullscreen === 'function') window.__tlExitSimulatedFullscreen();")
    }

    fun syncSubscriptions() {
        if (!isWebViewAlive) return
        safeEvalJs(adBlockEngine.buildSyncSubscriptionsScript(subscribedKeysProvider()))
    }

    fun syncNotInterestedProfile() {
        if (!isWebViewAlive) return
        safeEvalJs(adBlockEngine.buildSyncNotInterestedProfileScript(notInterestedProfileProvider()))
    }

    fun restoreNotInterestedCard(videoId: String) {
        if (!isWebViewAlive) return
        safeEvalJs(adBlockEngine.buildRestoreNotInterestedCardScript(videoId, notInterestedProfileProvider()))
    }

    fun clearCache() {
        if (isWebViewAlive) {
            watchWebView.clearCache(true)
        }
    }

    fun reloadCurrentIfActive() {
        if (isActive && isWebViewAlive) {
            watchWebView.reload()
        }
    }

    fun onPause(keepAliveForPip: Boolean) {
        if (isActive) saveCurrentProgress(force = true)
        val protect = keepAliveForPip || state == WatchPlayerState.PIP ||
            (isActive && !userPaused && repository.appSettings.value.autoPipEnabled)
        if (protect && isActive) {
            notifyEnteringPip()
        } else if (isWebViewAlive) {
            watchWebView.onPause()
        }
    }

    fun onStop(inPip: Boolean) {
        if (isActive) saveCurrentProgress(force = true)
        if (!inPip && isWebViewAlive) {
            watchWebView.setKeepPlayingInBackground(false)
            watchWebView.onPause()
        }
    }

    fun onResume() {
        if (isWebViewAlive) {
            if (isActive) {
                watchWebView.setKeepPlayingInBackground(true)
            }
            watchWebView.onResume()
            if (isActive && !userPaused && state != WatchPlayerState.PIP) {
                safeEvalJs(adBlockEngine.buildSetPipModeScript(false))
            }
        }
    }

    fun destroy() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        mainHandler.removeCallbacks(commitHideOverlayRunnable)
        mainHandler.removeCallbacks(safetyHideOverlayRunnable)
        cancelPendingSeekRetry()
        cancelMorphAnimator()
        if (isActive) saveCurrentProgress(force = true)
        if (isWebViewAlive) {
            isWebViewAlive = false
            watchWebView.setKeepPlayingInBackground(false)
            runCatching {
                watchWebView.apply {
                    stopLoading()
                    removeJavascriptInterface(WebBridge.INTERFACE_NAME)
                    destroy()
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewConfigured() {
        if (isWebViewAlive) return
        val webView = watchWebView
        isWebViewAlive = true
        updateSurfaceBackgroundForState()
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER
        webView.setLayerType(View.LAYER_TYPE_NONE, null)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(
            webView,
            !repository.appSettings.value.incognitoModeEnabled
        )
        syncYoutubeThemeCookie(cookieManager, isDarkMode())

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
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = userAgent
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            runCatching {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, isDarkMode())
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    adBlockEngine.buildDocumentStartAdBlockScript(
                        initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                        isWatchContainer = true,
                        initialPlaybackInFeeds = repository.appSettings.value.playbackInFeedsEnabled,
                        isDarkTheme = isDarkMode()
                    ),
                    YOUTUBE_ORIGIN_RULES
                )
            }
        }

        webView.addJavascriptInterface(WebBridge(this), WebBridge.INTERFACE_NAME)

        val transparentPoster = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap = transparentPoster

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (!isActive || !isWebViewAlive) return
                val currentUrl = view?.url
                if (currentUrl.isNullOrBlank() || currentUrl == "about:blank") return
                if (newProgress >= 10 && !hasInjectedLoad) {
                    hasInjectedLoad = true
                    injectWatchScript()
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                val clean = title?.replace(Regex("\\s*-\\s*YouTube\\s*$"), "")?.trim().orEmpty()
                if (clean.isNotBlank() && isActive && YoutubeUrlHelper.isWatchableVideoUrl(activeVideoUrl)) {
                    activeVideoTitle = clean
                    host.onWatchVideoMetaUpdated(activeVideoUrl, activeVideoTitle, activeVideoChannel)
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                if (callback != null) {
                    host.onWatchShowCustomView(view, callback)
                }
            }

            override fun onHideCustomView() {
                host.onWatchHideCustomView()
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (url.contains("googlevideo.com/videoplayback")) {
                    val headers = request.requestHeaders
                    val reqUa = headers?.get("User-Agent") ?: userAgent
                    val reqReferer = headers?.get("Referer")
                    val reqOrigin = headers?.get("Origin")
                    com.example.download.YoutubeStreamExtractor.recordWebViewInterceptedStream(
                        activeVideoId = activeVideoId,
                        rawUrl = url,
                        userAgent = reqUa,
                        refererHeader = reqReferer,
                        originHeader = reqOrigin
                    )
                }
                if (adBlockEngine.shouldBlockRequest(url)) {
                    return adBlockEngine.createResponseForBlockedUrl(url)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                val url = uri.toString()

                if (url == "about:blank") return false
                if (scheme == "share") {
                    host.onWatchShareRequested(activeVideoUrl, activeVideoTitle)
                    return true
                }

                val hostName = uri.host?.lowercase().orEmpty()
                val path = uri.path?.lowercase().orEmpty()
                if (hostName == "accounts.google.com" ||
                    hostName == "accounts.youtube.com" ||
                    hostName == "play.google.com" ||
                    url.contains("open_app", ignoreCase = true) ||
                    (hostName.endsWith("youtube.com") && path.startsWith("/signin"))
                ) {
                    return true
                }

                if (YoutubeUrlHelper.isWatchableVideoUrl(url)) {
                    val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
                    val nextId = YoutubeUrlHelper.extractVideoId(normalized)
                    if (nextId != null && nextId != activeVideoId) {
                        lastAutoResumedVideoId = null
                        userPaused = false
                        isBuffering = true
                        hasVideoFrameReady = false
                        updatePlayPauseUi(true)
                        updateBufferingUi()
                    }
                    activeVideoId = nextId
                    activeVideoUrl = normalized
                    return false
                }

                if (YoutubeUrlHelper.isInternalUrl(url)) {
                    val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
                    if (YoutubeUrlHelper.detectRoute(normalized) != AppRoute.WATCH) {
                        minimize(animate = true)
                        host.onWatchOpenBrowseUrl(normalized)
                        return true
                    }
                    return false
                }

                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url.isNullOrBlank() || url == "about:blank") return
                hasInjectedLoad = false
                if (isWatchLoadingOverlayShown) {
                    mainHandler.removeCallbacks(safetyHideOverlayRunnable)
                    mainHandler.postDelayed(safetyHideOverlayRunnable, 1200L)
                }
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    safeEvalJs(
                        adBlockEngine.buildDocumentStartAdBlockScript(
                            initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                            isWatchContainer = true,
                            initialPlaybackInFeeds = repository.appSettings.value.playbackInFeedsEnabled,
                            isDarkTheme = isDarkMode()
                        )
                    )
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (!isActive || !isWebViewAlive) return
                if (url.isNullOrBlank() || url == "about:blank") return
                if (!hasInjectedLoad) {
                    hasInjectedLoad = true
                    injectWatchScript()
                }
                if (isWatchLoadingOverlayShown) {
                    mainHandler.removeCallbacks(commitHideOverlayRunnable)
                    mainHandler.postDelayed(commitHideOverlayRunnable, 140L)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (!isActive || !isWebViewAlive) return
                if (url.isNullOrBlank() || url == "about:blank") return
                if (!hasInjectedLoad) {
                    hasInjectedLoad = true
                    injectWatchScript()
                } else {
                    safeEvalJs("if (typeof window.__tubeliteSyncAll === 'function') window.__tubeliteSyncAll();")
                    syncSubscriptions()
                }
                if (isWatchLoadingOverlayShown) {
                    mainHandler.removeCallbacks(commitHideOverlayRunnable)
                    mainHandler.postDelayed(commitHideOverlayRunnable, 60L)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    hideWatchLoadingOverlay(animate = true)
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                isWebViewAlive = false
                val wasActive = isActive
                val resumeUrl = activeVideoUrl
                val resumeSec = currentTimeSec
                val wasExpandedOrPip = state == WatchPlayerState.EXPANDED || state == WatchPlayerState.PIP
                replaceWatchWebView()
                if (wasActive && resumeUrl.isNotBlank() && !activity.isFinishing && !activity.isDestroyed) {
                    activeVideoId = null
                    mainHandler.post {
                        if (!activity.isFinishing && !activity.isDestroyed && isActive) {
                            openVideo(
                                url = resumeUrl,
                                explicitResumeSec = resumeSec,
                                startExpanded = wasExpandedOrPip
                            )
                        }
                    }
                    host.onWatchRendererRecovered()
                } else {
                    close(animate = false)
                }
                return true
            }
        }
    }

    private fun replaceWatchWebView(): KeepAliveWebView {
        val container = binding.watchZoomContainer
        val oldView = watchWebView
        val preservedId = oldView.id
        runCatching {
            oldView.stopLoading()
            oldView.removeJavascriptInterface(WebBridge.INTERFACE_NAME)
            container.removeView(oldView)
            oldView.destroy()
        }
        val fresh = KeepAliveWebView(activity).apply {
            id = preservedId
            setBackgroundColor(android.graphics.Color.BLACK)
            pivotX = 0f
            pivotY = 0f
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        container.addView(fresh, 0, lp)
        watchWebView = fresh
        isWebViewAlive = false
        hasInjectedLoad = false
        lastSurfaceBgColor = 0
        lastAppliedLandscapeWatch = null
        return fresh
    }

    private fun syncLoadingOverlaySurface() {
        val landscapeOrFull = host.isLandscapeWatchActive() || host.isFullscreenActive()
        binding.watchLoadingOverlay.setBackgroundColor(
            if (landscapeOrFull) android.graphics.Color.BLACK
            else ContextCompat.getColor(activity, R.color.yt_bg)
        )
        val boxLp = binding.watchLoadingVideoBox.layoutParams
        val desiredBoxH = if (landscapeOrFull) {
            ViewGroup.LayoutParams.MATCH_PARENT
        } else {
            ViewGroup.LayoutParams.WRAP_CONTENT
        }
        if (boxLp.height != desiredBoxH) {
            boxLp.height = desiredBoxH
            binding.watchLoadingVideoBox.layoutParams = boxLp
        }
    }

    private fun showWatchLoadingOverlay() {
        mainHandler.removeCallbacks(commitHideOverlayRunnable)
        mainHandler.removeCallbacks(safetyHideOverlayRunnable)
        if (state != WatchPlayerState.EXPANDED) {
            hideWatchLoadingOverlay(animate = false)
            return
        }
        syncLoadingOverlaySurface()
        binding.watchLoadingVideoBox.isVisible = true
        val overlay = binding.watchLoadingOverlay
        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.isVisible = true
        isWatchLoadingOverlayShown = true
        mainHandler.postDelayed(safetyHideOverlayRunnable, 1300L)
    }

    private fun hideWatchLoadingOverlay(animate: Boolean) {
        mainHandler.removeCallbacks(commitHideOverlayRunnable)
        mainHandler.removeCallbacks(safetyHideOverlayRunnable)
        val overlay = binding.watchLoadingOverlay
        overlay.animate().cancel()
        if (!isWatchLoadingOverlayShown && !overlay.isVisible) return
        isWatchLoadingOverlayShown = false
        if (!animate || !overlay.isVisible) {
            overlay.isVisible = false
            overlay.alpha = 1f
            return
        }
        overlay.animate()
            .alpha(0f)
            .setDuration(130L)
            .withEndAction {
                if (!isWatchLoadingOverlayShown) {
                    overlay.isVisible = false
                    overlay.alpha = 1f
                }
            }
            .start()
    }

    private fun injectWatchScript() {
        val script = adBlockEngine.buildInjectionScript(
            isDarkTheme = isDarkMode(),
            settings = repository.appSettings.value,
            isWatchWebView = true
        )
        safeEvalJs(script)
        syncSubscriptions()
        syncNotInterestedProfile()
        when (state) {
            WatchPlayerState.MINI -> safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(true))
            WatchPlayerState.PIP -> safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
            WatchPlayerState.EXPANDED -> {
                safeEvalJs(adBlockEngine.buildSetWatchMiniModeScript(false))
                safeEvalJs(adBlockEngine.buildSetPipModeScript(false))
                val landscapeWatch = host.isLandscapeWatchActive()
                lastAppliedLandscapeWatch = landscapeWatch
                safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(landscapeWatch))
            }
            WatchPlayerState.HIDDEN -> Unit
        }
    }

    private fun safeEvalJs(script: String, callback: ((String?) -> Unit)? = null) {
        if (!isWebViewAlive || activity.isFinishing || activity.isDestroyed) return
        runCatching {
            watchWebView.evaluateJavascript(script, callback)
        }
    }

    private fun availableParentW(): Int {
        val w = rootContainer.width - rootContainer.paddingLeft - rootContainer.paddingRight
        return w.coerceAtLeast(dp(320))
    }

    private fun availableAboveNavH(): Int {
        if (navDivider.isVisible && navDivider.top > rootContainer.paddingTop) {
            val h = navDivider.top - rootContainer.paddingTop
            lastKnownAboveNavH = h
            return h.coerceAtLeast(dp(240))
        }
        if (lastKnownAboveNavH > dp(200)) return lastKnownAboveNavH
        val full = rootContainer.height - rootContainer.paddingTop - rootContainer.paddingBottom
        return (full - dp(80)).coerceAtLeast(dp(240))
    }

    private fun availableFullH(): Int {
        return (rootContainer.height - rootContainer.paddingTop - rootContainer.paddingBottom)
            .coerceAtLeast(dp(240))
    }

    private fun availableFullHForExpand(): Int {
        val inset = if (host.isLandscapeWatchActive() || host.isFullscreenActive()) 0 else portraitBottomInsetPx
        return (availableFullH() - inset).coerceAtLeast(dp(240))
    }

    private data class MiniRect(val width: Int, val height: Int, val x: Float, val y: Float)

    private fun computeMiniTargetRect(parentW: Int, aboveNavH: Int): MiniRect {
        val desiredDp = if (isLargeMode) 292 else 232
        val targetW = dp(desiredDp).coerceAtMost((parentW - dp(24)).coerceAtLeast(dp(160)))
        val targetH = (targetW * 9f / 16f).roundToInt().coerceAtLeast(dp(90))
        val minX = dp(12).toFloat()
        val maxX = (parentW - targetW - dp(12)).coerceAtLeast(dp(12)).toFloat()
        val targetX = if (isSnappedLeft) minX else maxX
        val minY = dp(8).toFloat()
        val maxY = (aboveNavH - targetH - dp(12)).coerceAtLeast(dp(8)).toFloat()
        val targetY = if (lastRestingMiniY >= 0f) {
            lastRestingMiniY.coerceIn(minY, maxY)
        } else {
            maxY
        }
        return MiniRect(targetW, targetH, targetX, targetY)
    }

    private fun freezeWebViewDimensions(widthPx: Int, heightPx: Int) {
        val w = widthPx.coerceAtLeast(dp(320))
        val h = heightPx.coerceAtLeast(dp(180))
        frozenWebW = w
        frozenWebH = h
        videoLogicalW = minOf(w.toFloat(), h.toFloat() * 16f / 9f).coerceAtLeast(1f)
        val wLp = watchWebView.layoutParams
        if (wLp.width != w || wLp.height != h) {
            wLp.width = w
            wLp.height = h
            watchWebView.layoutParams = wLp
        }
        watchWebView.pivotX = 0f
        watchWebView.pivotY = 0f
    }

    private fun restoreWebViewMatchParent() {
        val wLp = watchWebView.layoutParams
        if (wLp.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            wLp.height != ViewGroup.LayoutParams.MATCH_PARENT
        ) {
            wLp.width = ViewGroup.LayoutParams.MATCH_PARENT
            wLp.height = ViewGroup.LayoutParams.MATCH_PARENT
            watchWebView.layoutParams = wLp
        }
        watchWebView.pivotX = 0f
        watchWebView.pivotY = 0f
        watchWebView.scaleX = 1f
        watchWebView.scaleY = 1f
    }

    private fun updateMiniScale(cardWidthPx: Int) {
        val logicalW = videoLogicalW.takeIf { it > 1f } ?: frozenWebW.toFloat().coerceAtLeast(1f)
        val scale = (cardWidthPx.toFloat() / logicalW).coerceIn(0.05f, 4f)
        watchWebView.pivotX = 0f
        watchWebView.pivotY = 0f
        watchWebView.scaleX = scale
        watchWebView.scaleY = scale
    }

    private fun applyPipScale(cardWidthPx: Int, cardHeightPx: Int) {
        val logicalW = videoLogicalW.takeIf { it > 1f } ?: frozenWebW.toFloat().coerceAtLeast(1f)
        val logicalH = (logicalW * 9f / 16f).coerceAtLeast(1f)
        watchWebView.pivotX = 0f
        watchWebView.pivotY = 0f
        watchWebView.scaleX = (cardWidthPx.toFloat() / logicalW).coerceIn(0.05f, 6f)
        watchWebView.scaleY = (cardHeightPx.toFloat() / logicalH).coerceIn(0.05f, 6f)
    }

    private fun updateSurfaceBackgroundForState() {
        val portraitExpanded = state == WatchPlayerState.EXPANDED &&
            !host.isLandscapeWatchActive() &&
            !host.isFullscreenActive()
        val bgColor = if (portraitExpanded) {
            ContextCompat.getColor(activity, R.color.yt_bg)
        } else {
            android.graphics.Color.BLACK
        }
        if (lastSurfaceBgColor == bgColor) return
        lastSurfaceBgColor = bgColor
        binding.miniPlayerCard.setCardBackgroundColor(bgColor)
        binding.miniVideoContainer.setBackgroundColor(bgColor)
        binding.watchZoomContainer.setBackgroundColor(bgColor)
        if (isWebViewAlive) {
            watchWebView.setBackgroundColor(bgColor)
        }
    }

    private fun applyExpandedCardLayout(clearTransform: Boolean) {
        updateSurfaceBackgroundForState()
        val card = binding.miniPlayerCard
        if (card.radius != 0f) card.radius = 0f
        if (card.strokeWidth != 0) card.strokeWidth = 0
        val desiredElevation = 16f * density
        if (card.cardElevation != desiredElevation) card.cardElevation = desiredElevation
        if (clearTransform) {
            if (card.translationX != 0f) card.translationX = 0f
            if (card.translationY != 0f) card.translationY = 0f
        }
        val lp = card.layoutParams as? ConstraintLayout.LayoutParams
        if (lp != null) {
            val bottomMargin = if (host.isLandscapeWatchActive() || host.isFullscreenActive()) 0 else portraitBottomInsetPx
            val changed = lp.width != 0 ||
                lp.height != 0 ||
                lp.topToTop != ConstraintLayout.LayoutParams.PARENT_ID ||
                lp.startToStart != ConstraintLayout.LayoutParams.PARENT_ID ||
                lp.endToEnd != ConstraintLayout.LayoutParams.PARENT_ID ||
                lp.bottomToBottom != ConstraintLayout.LayoutParams.PARENT_ID ||
                lp.bottomToTop != ConstraintLayout.LayoutParams.UNSET ||
                lp.leftMargin != 0 ||
                lp.topMargin != 0 ||
                lp.rightMargin != 0 ||
                lp.bottomMargin != bottomMargin
            if (changed) {
                lp.width = 0
                lp.height = 0
                lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                lp.endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
                lp.bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
                lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
                lp.setMargins(0, 0, 0, bottomMargin)
                card.layoutParams = lp
            }
        }
        if (binding.miniTouchOverlay.isVisible) binding.miniTouchOverlay.isVisible = false
        if (binding.miniControlsOverlay.isVisible) binding.miniControlsOverlay.isVisible = false
        if (binding.miniPlayerProgress.isVisible) binding.miniPlayerProgress.isVisible = false
        updateBufferingUi()
    }

    private fun applyMiniCardRestLayout() {
        updateSurfaceBackgroundForState()
        val card = binding.miniPlayerCard
        val parentW = availableParentW()
        val aboveNavH = availableAboveNavH()
        if (frozenWebW <= 0 || frozenWebH <= 0) {
            freezeWebViewDimensions(parentW, aboveNavH)
        }
        val rect = computeMiniTargetRect(parentW, aboveNavH)
        lastRestingMiniY = rect.y

        card.isVisible = true
        card.radius = 14f * density
        card.strokeWidth = dp(1)
        card.cardElevation = 16f * density
        card.translationX = rect.x
        card.translationY = rect.y

        val lp = card.layoutParams as? ConstraintLayout.LayoutParams
        if (lp != null) {
            lp.width = rect.width
            lp.height = rect.height
            lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            lp.endToEnd = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
            lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
            lp.setMargins(0, 0, 0, 0)
            card.layoutParams = lp
        }
        updateMiniScale(rect.width)
        binding.miniTouchOverlay.isVisible = true
        binding.miniPlayerProgress.isVisible = true
        binding.miniControlsOverlay.isVisible = controlsVisible
        updateBufferingUi()
    }

    private fun startMorphAnimation(
        fromProgress: Float,
        toProgress: Float,
        startX: Float,
        startY: Float,
        startW: Int,
        startH: Int,
        endX: Float,
        endY: Float,
        endW: Int,
        endH: Int,
        startR: Float,
        endR: Float,
        durationMs: Long,
        onComplete: () -> Unit
    ) {
        cancelMorphAnimator()
        var cancelled = false
        val animator = ValueAnimator.ofFloat(fromProgress, toProgress).apply {
            duration = durationMs
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { anim ->
                val p = anim.animatedValue as Float
                applyMorphFrame(
                    progress = p,
                    startX = startX,
                    startY = startY,
                    startW = startW,
                    startH = startH,
                    endX = endX,
                    endY = endY,
                    endW = endW,
                    endH = endH,
                    startR = startR,
                    endR = endR
                )
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    morphAnimator = null
                    if (!cancelled) onComplete()
                }
            })
        }
        morphAnimator = animator
        animator.start()
    }

    private fun applyMorphFrame(
        progress: Float,
        startX: Float,
        startY: Float,
        startW: Int,
        startH: Int,
        endX: Float,
        endY: Float,
        endW: Int,
        endH: Int,
        startR: Float,
        endR: Float
    ) {
        val p = progress.coerceIn(0f, 1f)
        val curW = lerpInt(startW, endW, p).coerceAtLeast(1)
        val curH = lerpInt(startH, endH, p).coerceAtLeast(1)
        val curX = lerp(startX, endX, p)
        val curY = lerp(startY, endY, p)
        val curR = lerp(startR, endR, p)

        val card = binding.miniPlayerCard
        val lp = card.layoutParams as? ConstraintLayout.LayoutParams
        if (lp != null) {
            if (lp.width != curW || lp.height != curH ||
                lp.topToTop != ConstraintLayout.LayoutParams.PARENT_ID ||
                lp.startToStart != ConstraintLayout.LayoutParams.PARENT_ID ||
                lp.bottomToTop != ConstraintLayout.LayoutParams.UNSET ||
                lp.bottomToBottom != ConstraintLayout.LayoutParams.UNSET
            ) {
                lp.width = curW
                lp.height = curH
                lp.topToTop = ConstraintLayout.LayoutParams.PARENT_ID
                lp.startToStart = ConstraintLayout.LayoutParams.PARENT_ID
                lp.endToEnd = ConstraintLayout.LayoutParams.UNSET
                lp.bottomToBottom = ConstraintLayout.LayoutParams.UNSET
                lp.bottomToTop = ConstraintLayout.LayoutParams.UNSET
                lp.setMargins(0, 0, 0, 0)
                card.layoutParams = lp
            }
        }
        card.translationX = curX
        card.translationY = curY
        card.radius = curR
        card.strokeWidth = if (p > 0.35f) dp(1) else 0
        card.cardElevation = lerp(8f * density, 16f * density, p)

        val logicalW = videoLogicalW.takeIf { it > 1f } ?: startW.toFloat().coerceAtLeast(1f)
        val endScale = (endW.toFloat() / logicalW).coerceIn(0.05f, 4f)
        val scale = lerp(1.0f, endScale, p)
        watchWebView.pivotX = 0f
        watchWebView.pivotY = 0f
        watchWebView.scaleX = scale
        watchWebView.scaleY = scale
    }

    private fun cancelMorphAnimator() {
        morphAnimator?.cancel()
        morphAnimator = null
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMiniDragAndTapGestures() {
        var downRawX = 0f
        var downRawY = 0f
        var startTransX = 0f
        var startTransY = 0f
        var dragging = false
        var velocityTracker: VelocityTracker? = null

        fun recycleTracker() {
            velocityTracker?.recycle()
            velocityTracker = null
        }

        val touchListener = View.OnTouchListener { view, event ->
            if (state != WatchPlayerState.MINI || isDismissingMini) return@OnTouchListener false
            val card = binding.miniPlayerCard
            val parentW = availableParentW()
            val aboveNavH = availableAboveNavH()
            val minX = dp(12).toFloat()
            val maxX = (parentW - card.width - dp(12)).coerceAtLeast(dp(12)).toFloat()
            val minY = dp(8).toFloat()
            val maxY = (aboveNavH - card.height - dp(12)).coerceAtLeast(dp(8)).toFloat()

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    card.animate().cancel()
                    recycleTracker()
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startTransX = card.translationX
                    startTransY = card.translationY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    velocityTracker?.addMovement(event)
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > 14f || abs(dy) > 14f)) {
                        dragging = true
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    if (dragging) {
                        card.translationX = startTransX + dx
                        card.translationY = (startTransY + dy).coerceIn(minY, maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    velocityTracker?.addMovement(event)
                    velocityTracker?.computeCurrentVelocity(1000)
                    val vx = velocityTracker?.xVelocity ?: 0f
                    recycleTracker()
                    if (dragging) {
                        val dx = event.rawX - downRawX
                        val edgeAllowance = card.width * 0.28f
                        val flingRight = vx > 900f && dx > dp(32)
                        val flingLeft = vx < -900f && dx < -dp(32)
                        val pastEdge = card.translationX > maxX + edgeAllowance ||
                            card.translationX < minX - edgeAllowance
                        val largeSwipe = abs(dx) > card.width * 0.58f
                        if (event.actionMasked == MotionEvent.ACTION_UP && (pastEdge || flingRight || flingLeft || largeSwipe)) {
                            saveCurrentProgress(force = true)
                            isDismissingMini = true
                            binding.miniTouchOverlay.isVisible = false
                            binding.miniControlsOverlay.isVisible = false
                            val dismissRight = if (abs(vx) > 400f) vx > 0f else dx >= 0f
                            val targetX = if (dismissRight) parentW.toFloat() else -card.width.toFloat() - dp(24)
                            if (isWebViewAlive) {
                                watchWebView.setKeepPlayingInBackground(false)
                                safeEvalJs(adBlockEngine.buildStopWatchPlaybackScript())
                            }
                            card.animate().cancel()
                            card.animate()
                                .translationX(targetX)
                                .alpha(0f)
                                .setDuration(150L)
                                .setListener(object : AnimatorListenerAdapter() {
                                    override fun onAnimationEnd(animation: Animator) {
                                        card.animate().setListener(null)
                                        close(animate = false)
                                    }

                                    override fun onAnimationCancel(animation: Animator) {
                                        card.animate().setListener(null)
                                        if (isDismissingMini) {
                                            close(animate = false)
                                        }
                                    }
                                })
                                .start()
                        } else {
                            val centerX = card.translationX + card.width / 2f
                            isSnappedLeft = centerX < parentW / 2f
                            val snapX = if (isSnappedLeft) minX else maxX
                            lastRestingMiniY = card.translationY.coerceIn(minY, maxY)
                            card.animate()
                                .translationX(snapX)
                                .setInterpolator(DecelerateInterpolator())
                                .setDuration(190L)
                                .setListener(null)
                                .start()
                        }
                        dragging = false
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        setControlsVisible(!controlsVisible)
                    }
                    true
                }
                else -> false
            }
        }
        binding.miniTouchOverlay.setOnTouchListener(touchListener)
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible && state == WatchPlayerState.MINI
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        val overlay = binding.miniControlsOverlay
        overlay.animate().cancel()
        if (controlsVisible) {
            overlay.alpha = 0f
            overlay.isVisible = true
            overlay.animate().alpha(1f).setDuration(120L).start()
            updateTimeUi()
            if (isPlaying) scheduleAutoHideControls()
        } else if (overlay.isVisible) {
            overlay.animate()
                .alpha(0f)
                .setDuration(140L)
                .withEndAction {
                    if (!controlsVisible) overlay.isVisible = false
                }
                .start()
        } else {
            overlay.isVisible = false
        }
        updateBufferingUi()
    }

    private fun scheduleAutoHideControls() {
        mainHandler.removeCallbacks(autoHideControlsRunnable)
        mainHandler.postDelayed(autoHideControlsRunnable, 3000L)
    }

    private fun saveCurrentProgress(force: Boolean) {
        val url = activeVideoUrl
        if (url.isBlank() || currentTimeSec < 1) return
        val now = System.currentTimeMillis()
        if (!force && now - lastProgressSaveAtMs < 10_000L) return
        lastProgressSaveAtMs = now
        host.onWatchPlaybackProgress(url, currentTimeSec, durationSec)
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
        val showMiniOrPip = (state == WatchPlayerState.MINI || state == WatchPlayerState.PIP) &&
            isBuffering &&
            !controlsVisible
        binding.miniBufferingSpinner.isVisible = showMiniOrPip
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

    private fun maybeAutoResumeVideo(url: String) {
        if (YoutubeUrlHelper.detectRoute(url) != AppRoute.WATCH) return
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        if (videoId == lastAutoResumedVideoId) return
        lastAutoResumedVideoId = videoId

        val explicitSec = pendingExplicitResumeSec
        pendingExplicitResumeSec = 0

        if (explicitSec > 1) {
            applySeekWithRetry(url, explicitSec, attemptsLeft = 6, delayMs = 160L)
        } else {
            activity.lifecycleScope.launch {
                val savedSec = runCatching { repository.getResumePositionSec(url) }.getOrDefault(0)
                if (savedSec >= 5 && isActive && !activity.isFinishing && !activity.isDestroyed) {
                    applySeekWithRetry(url, savedSec, attemptsLeft = 6, delayMs = 160L)
                }
            }
        }
    }

    private fun applySeekWithRetry(url: String, targetSec: Int, attemptsLeft: Int, delayMs: Long) {
        cancelPendingSeekRetry()
        if (!isWebViewAlive || !isActive || activity.isFinishing || activity.isDestroyed || attemptsLeft <= 0) return
        if (lastManualSeekAtMs >= openedVideoAtMs && lastManualSeekAtMs > 0L) return
        val targetId = YoutubeUrlHelper.extractVideoId(url) ?: return
        if (targetId != activeVideoId) return

        val runnable = Runnable {
            if (!isWebViewAlive || !isActive || activity.isFinishing || activity.isDestroyed) return@Runnable
            if (lastManualSeekAtMs >= openedVideoAtMs && lastManualSeekAtMs > 0L) return@Runnable
            if (targetId != activeVideoId) return@Runnable
            safeEvalJs(adBlockEngine.buildSeekToScript(targetSec)) { res ->
                if (res != "true") {
                    applySeekWithRetry(url, targetSec, attemptsLeft - 1, delayMs = 260L)
                }
            }
        }
        seekRetryRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingSeekRetry() {
        seekRetryRunnable?.let { mainHandler.removeCallbacks(it) }
        seekRetryRunnable = null
    }

    // --- WebBridge.BridgeListener ---

    override fun onPlaybackStateChanged(isPlaying: Boolean) {
        if (!isActive) return
        if (!isPlaying && !userPaused && android.os.SystemClock.uptimeMillis() < protectPlaybackUntilMs) {
            safeEvalJs(adBlockEngine.buildProtectWatchPlaybackScript(5000L))
            return
        }
        if (this.isPlaying == isPlaying) return
        userPaused = !isPlaying
        updatePlayPauseUi(isPlaying)
        if (!isPlaying) {
            isBuffering = false
            updateBufferingUi()
        }
        host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
    }

    override fun onVideoMetaUpdated(url: String, title: String, channelName: String) {
        if (!isActive || url == "about:blank") return
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        activeVideoUrl = normalized
        YoutubeUrlHelper.extractVideoId(normalized)?.let { activeVideoId = it }
        if (title.isNotBlank()) activeVideoTitle = title
        if (channelName.isNotBlank()) activeVideoChannel = channelName
        if (YoutubeUrlHelper.isWatchableVideoUrl(normalized)) {
            host.onWatchVideoMetaUpdated(normalized, activeVideoTitle, activeVideoChannel)
            maybeAutoResumeVideo(normalized)
        }
    }

    override fun onRouteChanged(url: String) {
        if (!isActive || url == "about:blank") return
        val route = YoutubeUrlHelper.detectRoute(url)
        if (route == AppRoute.WATCH) {
            val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
            activeVideoUrl = normalized
            val newId = YoutubeUrlHelper.extractVideoId(normalized)
            if (newId != null && newId != activeVideoId) {
                activeVideoId = newId
                lastAutoResumedVideoId = null
                userPaused = false
                isBuffering = true
                hasVideoFrameReady = false
                updatePlayPauseUi(true)
                updateBufferingUi()
            }
            if (newId != null && newId != lastAutoResumedVideoId) {
                maybeAutoResumeVideo(normalized)
            }
            host.onWatchStateChanged(state, activeVideoUrl, isPlaying)
        }
    }

    override fun onSwipeRefreshAllowedChanged(allowed: Boolean) = Unit

    override fun onAdSkipped() {
        host.onWatchAdSkipped()
    }

    override fun onShareRequested(url: String, title: String) {
        host.onWatchShareRequested(
            url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) } ?: activeVideoUrl,
            title.ifBlank { activeVideoTitle }
        )
    }

    override fun onDownloadRequested(url: String, title: String, channelName: String) {
        host.onWatchDownloadRequested(
            url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) } ?: activeVideoUrl,
            title.ifBlank { activeVideoTitle },
            channelName.ifBlank { activeVideoChannel }
        )
    }

    override fun onSaveRequested(url: String, title: String, channelName: String) {
        host.onWatchSaveRequested(
            url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) } ?: activeVideoUrl,
            title.ifBlank { activeVideoTitle },
            channelName.ifBlank { activeVideoChannel }
        )
    }

    override fun onSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) {
        val cleanName = channelName.takeUnless { it.equals("YouTube Channel", ignoreCase = true) }.orEmpty()
        host.onWatchSubscribeRequested(
            cleanName.ifBlank { activeVideoChannel },
            channelUrl,
            avatarUrl
        )
    }

    override fun onNotInterestedRequested(url: String, title: String, channelName: String, channelUrl: String) {
        host.onWatchNotInterestedRequested(url, title, channelName, channelUrl)
    }

    override fun onOpenCardMenuRequested(url: String, title: String, channelName: String, channelUrl: String) {
        host.onWatchOpenCardMenuRequested(url, title, channelName, channelUrl)
    }

    override fun onPlaybackProgress(url: String, positionSec: Int, durationSec: Int) {
        if (!isActive || isNativeScrubbing) return
        if (android.os.SystemClock.uptimeMillis() < ignoreProgressUntilMs) return
        currentTimeSec = positionSec.coerceAtLeast(0)
        if (currentTimeSec > 0 && !hasVideoFrameReady) {
            hasVideoFrameReady = true
            updateBufferingUi()
        }
        if (durationSec > 0) {
            this.durationSec = durationSec
            com.example.download.YoutubeStreamExtractor.recordWebViewVideoMeta(
                videoId = activeVideoId,
                title = activeVideoTitle,
                channelName = activeVideoChannel,
                durationSec = durationSec
            )
            val permille = ((currentTimeSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.miniPlayerProgress.progress = permille
            host.onWatchProgressBarChanged(permille)
        }
        if (controlsVisible) {
            updateTimeUi()
        }
        host.onWatchPlaybackProgress(
            url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) } ?: activeVideoUrl,
            currentTimeSec,
            this.durationSec
        )
    }

    override fun onOpenBrowseUrlRequested(url: String) {
        if (!isActive) return
        minimize(animate = true)
        host.onWatchOpenBrowseUrl(YoutubeUrlHelper.normalizeToMobileUrl(url))
    }

    override fun onMinimizeRequested() {
        minimize(animate = true)
    }

    override fun onBufferingStateChanged(isBuffering: Boolean) {
        if (this.isBuffering == isBuffering) return
        this.isBuffering = isBuffering
        updateBufferingUi()
    }

    override fun onMuteStateChanged(isMuted: Boolean) {
        if (this.isMuted == isMuted) return
        updateMuteUi(isMuted)
    }

    override fun onVideoReady() {
        hasVideoFrameReady = true
        isBuffering = false
        updateBufferingUi()
        hideWatchLoadingOverlay(animate = true)
    }

    override fun onVideoMenuOpenChanged(isOpen: Boolean) {
        if (!isActive) return
        host.onWatchVideoMenuOpenChanged(isOpen)
    }

    override fun onSimulatedFullscreenChanged(isFullscreen: Boolean) {
        if (!isActive) return
        host.onWatchSimulatedFullscreenChanged(isFullscreen)
    }

    override fun onScrubberTouchActiveChanged(active: Boolean) {
        binding.watchZoomContainer.setChildScrubberTouchActive(active)
        if (active) {
            lastManualSeekAtMs = android.os.SystemClock.uptimeMillis()
            cancelPendingSeekRetry()
        }
    }

    override fun onPlayerControlsVisibilityChanged(visible: Boolean) {
        if (!isActive) return
        host.onWatchPlayerControlsVisibilityChanged(visible)
    }

    companion object {
        private val YOUTUBE_ORIGIN_RULES = setOf(
            "https://m.youtube.com",
            "https://youtube.com",
            "https://www.youtube.com",
            "https://music.youtube.com"
        )

        fun syncYoutubeThemeCookie(cookieManager: CookieManager, dark: Boolean) {
            runCatching {
                val domains = arrayOf("https://m.youtube.com", "https://www.youtube.com")
                for (origin in domains) {
                    val existing = cookieManager.getCookie(origin).orEmpty()
                    val prefToken = existing.split(';')
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("PREF=") }
                        ?.removePrefix("PREF=")
                        .orEmpty()
                    val parts = prefToken.split('&')
                        .filter { it.isNotBlank() && !it.startsWith("f6=") }
                        .toMutableList()
                    if (dark) {
                        parts.add("f6=400")
                    }
                    val nextPref = parts.joinToString("&")
                    val cookieVal = "PREF=$nextPref; Domain=.youtube.com; Path=/; Secure"
                    cookieManager.setCookie(origin, cookieVal)
                }
            }
        }

        private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
        private fun lerpInt(a: Int, b: Int, t: Float): Int = (a + (b - a) * t).roundToInt()
    }
}
