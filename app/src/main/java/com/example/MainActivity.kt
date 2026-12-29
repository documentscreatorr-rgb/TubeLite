package com.example

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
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
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.adblock.AdBlockEngine
import com.example.data.repository.AppSettings
import com.example.data.repository.LibraryRepository
import com.example.data.repository.LibraryTab
import com.example.databinding.ActivityMainBinding
import com.example.ui.download.DownloadQualityBottomSheet
import com.example.ui.library.LibraryFragment
import com.example.ui.miniplayer.MiniPlayerController
import com.example.ui.player.LandscapeGestureController
import com.example.ui.player.LandscapeZoomController
import com.example.ui.player.ZoomableFrameLayout
import com.example.ui.search.SearchSuggestionAdapter
import com.example.ui.search.SearchSuggestionItem
import com.example.ui.search.SearchSuggestionsFetcher
import com.example.ui.settings.SettingsBottomSheet
import com.example.ui.subscriptions.SubscriptionsFragment
import com.example.web.AppRoute
import com.example.web.WebBridge
import com.example.web.YoutubeUrlHelper
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity :
    AppCompatActivity(),
    WebBridge.BridgeListener,
    LibraryFragment.Host,
    SubscriptionsFragment.Host,
    SettingsBottomSheet.Host,
    DownloadQualityBottomSheet.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LibraryRepository
    private lateinit var adBlockEngine: AdBlockEngine
    private lateinit var miniPlayerController: MiniPlayerController

    private val mainHandler = Handler(Looper.getMainLooper())
    private var splashDismissed = false
    private val splashFallbackRunnable = Runnable { dismissSplash() }

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isFullscreen = false
    private var isLandscapeWatch = false
    private var isLibraryVisible = false
    private var isSubscriptionsVisible = false
    private var isSearchOverlayVisible = false
    private var isVideoPlaying = false
    private lateinit var landscapeZoomController: LandscapeZoomController
    private lateinit var landscapeGestureController: LandscapeGestureController
    private var isMiniPlayerPlaying = false
    private var enteringPipMode = false
    private var isMainWatchHandoffActive = false
    private var handoffSnapshotSec = 0
    private var handoffStartedAtMs = 0L
    private val handoffSafetyRunnable = Runnable { finishWatchToMiniHandoff() }
    private var suppressMiniAutoCloseUntilMs: Long = 0L
    private var suppressLandscapeWatchUntilMs: Long = 0L
    private var isSwipeAllowedFromJs = true
    private var hasMainFrameError = false
    private var suppressNavSelection = false
    private var isWebViewAlive = false
    private var hasInjectedCurrentLoad = false
    private var wasMiniActiveForBridge = false
    private var lastPipParamsSignature: String? = null

    private var currentVideoUrl: String = YoutubeUrlHelper.HOME_URL
    private var currentVideoTitle: String = ""
    private var currentVideoChannel: String = ""
    private var lastSearchQuery: String = ""
    private var lastHistoryVideoId: String? = null
    private var lastAutoResumedVideoId: String? = null
    private var pendingExplicitResumeSec: Int = 0
    private var lastBackPressedAt: Long = 0L
    private var subscribedChannelKeys: List<String> = emptyList()
    private lateinit var searchSuggestionAdapter: SearchSuggestionAdapter
    private var searchFetchJob: Job? = null
    private var liveSuggestions: List<String> = emptyList()

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var isPipReceiverRegistered = false

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PIP_CONTROL) return
            val controlType = intent.getIntExtra(EXTRA_PIP_CONTROL_TYPE, -1)
            val miniActive = ::miniPlayerController.isInitialized && miniPlayerController.isActive
            when (controlType) {
                PIP_CONTROL_REWIND -> {
                    if (miniActive) {
                        miniPlayerController.seekByFromSystemPip(-10)
                    } else {
                        safeEvalJs(adBlockEngine.buildMainSeekByScript(-10))
                    }
                }
                PIP_CONTROL_PLAY_PAUSE -> {
                    if (miniActive) {
                        miniPlayerController.togglePlayPauseFromSystemPip()
                    } else {
                        safeEvalJs(adBlockEngine.buildMainTogglePlayScript()) { res ->
                            val nowPlaying = res == "true"
                            if (isVideoPlaying != nowPlaying) {
                                isVideoPlaying = nowPlaying
                                updateKeepScreenOnFlag()
                            }
                            updateSystemPipParams()
                        }
                    }
                }
                PIP_CONTROL_FORWARD -> {
                    if (miniActive) {
                        miniPlayerController.seekByFromSystemPip(10)
                    } else {
                        safeEvalJs(adBlockEngine.buildMainSeekByScript(10))
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = (application as TubeLiteApp).repository
        adBlockEngine = AdBlockEngine(
            isEnabled = repository.appSettings.value.adBlockEnabled,
            onBlockedCountChanged = { count ->
                mainHandler.post { repository.setBlockedCount(count) }
            }
        )
        adBlockEngine.setInitialBlockedCount(repository.blockedCount.value)

        applySystemBarAppearance()
        applyWindowInsets()
        setupWebView()
        setupLandscapeZoom()
        setupTopHeader()
        setupSearchOverlay()
        setupMiniPlayer()
        setupSwipeRefresh()
        setupBottomNavigation()
        setupIncognitoBanner()
        setupOfflineOverlay()
        setupBackNavigation()
        registerNetworkMonitor()
        ContextCompat.registerReceiver(
            this,
            pipActionReceiver,
            IntentFilter(ACTION_PIP_CONTROL),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        isPipReceiverRegistered = true

        mainHandler.postDelayed(splashFallbackRunnable, 2000L)

        val initialUrl = extractIncomingUrl(intent) ?: YoutubeUrlHelper.HOME_URL
        if (savedInstanceState != null) {
            binding.webView.restoreState(savedInstanceState)
            currentVideoUrl = savedInstanceState.getString(STATE_CURRENT_URL, initialUrl)
            currentVideoTitle = savedInstanceState.getString(STATE_CURRENT_TITLE, "")
            currentVideoChannel = savedInstanceState.getString(STATE_CURRENT_CHANNEL, "")
            isLibraryVisible = savedInstanceState.getBoolean(STATE_LIBRARY_VISIBLE, false)
            isSubscriptionsVisible = savedInstanceState.getBoolean(STATE_SUBSCRIPTIONS_VISIBLE, false)
            dismissSplash()
        } else if (isNetworkAvailable()) {
            loadUrlInWebView(initialUrl)
        } else {
            showOfflineOverlay()
            dismissSplash()
        }

        if (supportFragmentManager.findFragmentByTag(LibraryFragment.TAG) == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.libraryContainer, LibraryFragment(), LibraryFragment.TAG)
                .commitNow()
        }
        if (supportFragmentManager.findFragmentByTag(SubscriptionsFragment.TAG) == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.subscriptionsContainer, SubscriptionsFragment(), SubscriptionsFragment.TAG)
                .commitNow()
        }

        applyAppSettingsToUi(repository.appSettings.value)

        when {
            isSubscriptionsVisible -> {
                selectBottomNavProgrammatically(R.id.nav_subscriptions)
                showSubscriptionsContent(animate = false)
            }
            isLibraryVisible -> {
                selectBottomNavProgrammatically(R.id.nav_library)
                showLibraryContent(animate = false)
            }
            else -> syncUiForUrl(currentVideoUrl)
        }

        observeSettings()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractIncomingUrl(intent)?.let { incoming ->
            if (YoutubeUrlHelper.isWatchableVideoUrl(incoming) ||
                YoutubeUrlHelper.detectRoute(incoming) == AppRoute.SHORTS
            ) {
                miniPlayerController.close(animate = false)
            }
            showWebViewContent(animate = false)
            loadUrlInWebView(incoming)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isWebViewAlive) {
            runCatching { binding.webView.saveState(outState) }
        }
        outState.putBoolean(STATE_LIBRARY_VISIBLE, isLibraryVisible)
        outState.putBoolean(STATE_SUBSCRIPTIONS_VISIBLE, isSubscriptionsVisible)
        outState.putString(STATE_CURRENT_URL, currentVideoUrl)
        outState.putString(STATE_CURRENT_TITLE, currentVideoTitle)
        outState.putString(STATE_CURRENT_CHANNEL, currentVideoChannel)
    }

    private fun extractIncomingUrl(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val data = intent.dataString ?: return null
        return if (YoutubeUrlHelper.isInternalUrl(data)) {
            YoutubeUrlHelper.normalizeToMobileUrl(data)
        } else {
            null
        }
    }

    private fun isDarkModeActive(): Boolean {
        val nightModeFlags = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return nightModeFlags == Configuration.UI_MODE_NIGHT_YES
    }

    private fun applySystemBarAppearance() {
        val dark = isDarkModeActive()
        val controller = WindowCompat.getInsetsController(window, binding.root)
        controller.isAppearanceLightStatusBars = !dark
        controller.isAppearanceLightNavigationBars = !dark
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, windowInsets ->
            if (isFullscreen || isLandscapeWatch || isInPipModeSafe()) {
                binding.rootContainer.updatePadding(top = 0, left = 0, right = 0)
                binding.bottomNavigation.updatePadding(bottom = 0)
            } else {
                val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
                binding.rootContainer.updatePadding(
                    top = systemBars.top,
                    left = systemBars.left,
                    right = systemBars.right
                )
                binding.bottomNavigation.updatePadding(bottom = systemBars.bottom)
            }
            windowInsets
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webView
        isWebViewAlive = true
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.yt_bg))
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
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            javaScriptCanOpenWindowsAutomatically = false
            userAgentString = MOBILE_CHROME_USER_AGENT
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, isDarkModeActive())
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    adBlockEngine.buildDocumentStartAdBlockScript(
                        initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                        isMiniPlayer = false
                    ),
                    YOUTUBE_ORIGIN_RULES
                )
            }
        }

        webView.addJavascriptInterface(WebBridge(this), WebBridge.INTERFACE_NAME)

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

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                val url = uri.toString()

                if (scheme == "share") {
                    shareLink(currentVideoUrl, currentVideoTitle)
                    return true
                }

                val host = uri.host?.lowercase().orEmpty()
                val path = uri.path?.lowercase().orEmpty()

                if (scheme == "intent" || scheme == "vnd.youtube" || scheme == "youtube") {
                    val extracted = YoutubeUrlHelper.extractVideoId(url)
                    if (extracted != null) {
                        loadUrlInWebView(YoutubeUrlHelper.buildWatchUrl(extracted))
                    } else if (isCurrentlyOnWatchPage()) {
                        showSnackbar(getString(R.string.msg_signin_blocked_inapp))
                    }
                    return true
                }

                // Never kick user out to Google Sign-In, Play Store, or YouTube app
                if (host == "accounts.google.com" ||
                    host == "accounts.youtube.com" ||
                    host == "play.google.com" ||
                    url.contains("open_app", ignoreCase = true) ||
                    (host.endsWith("youtube.com") && path.startsWith("/signin"))
                ) {
                    if (isCurrentlyOnWatchPage()) {
                        showSnackbar(getString(R.string.msg_signin_blocked_inapp))
                    }
                    return true
                }

                if (repository.appSettings.value.hideShortsEnabled &&
                    host.endsWith("youtube.com") &&
                    path.startsWith("/shorts")
                ) {
                    val videoId = YoutubeUrlHelper.extractVideoId(url)
                    val redirectUrl = if (videoId != null) {
                        YoutubeUrlHelper.buildWatchUrl(videoId)
                    } else {
                        YoutubeUrlHelper.HOME_URL
                    }
                    loadUrlInWebView(redirectUrl)
                    return true
                }

                if (YoutubeUrlHelper.isInternalUrl(url)) {
                    return false
                }

                openExternalLink(uri)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                hasMainFrameError = false
                hasInjectedCurrentLoad = false
                binding.pageProgressBar.isVisible =
                    !isLibraryVisible && !isSubscriptionsVisible && !isFullscreen
                binding.pageProgressBar.progress = 15
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    safeEvalJs(
                        adBlockEngine.buildDocumentStartAdBlockScript(
                            initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                            isMiniPlayer = false
                        )
                    )
                }
                if (isMainWatchHandoffActive && !YoutubeUrlHelper.isWatchableVideoUrl(url)) {
                    finishWatchToMiniHandoff()
                }
                if (::miniPlayerController.isInitialized && miniPlayerController.isActive) {
                    safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
                }
                if (!url.isNullOrBlank()) {
                    syncUiForUrl(url)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.swipeRefreshLayout.isRefreshing = false
                binding.pageProgressBar.isVisible = false
                if (!hasMainFrameError && !isLibraryVisible && !isSubscriptionsVisible) {
                    binding.offlineOverlay.root.isVisible = false
                    binding.swipeRefreshLayout.isVisible = true
                }
                if (!hasInjectedCurrentLoad) {
                    hasInjectedCurrentLoad = true
                    injectAdBlockAndCleanup()
                } else {
                    safeEvalJs("if (typeof window.__tubeliteSyncAll === 'function') window.__tubeliteSyncAll();")
                    syncSubscriptionsToWebView()
                    if (::miniPlayerController.isInitialized && miniPlayerController.isActive) {
                        safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
                    }
                }
                if (!url.isNullOrBlank()) {
                    syncUiForUrl(url)
                }
                dismissSplash()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank()) {
                    syncUiForUrl(url)
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val errorCode = error?.errorCode ?: return
                    if (errorCode == ERROR_HOST_LOOKUP ||
                        errorCode == ERROR_CONNECT ||
                        errorCode == ERROR_TIMEOUT ||
                        errorCode == ERROR_IO ||
                        !isNetworkAvailable()
                    ) {
                        hasMainFrameError = true
                        binding.swipeRefreshLayout.isRefreshing = false
                        binding.pageProgressBar.isVisible = false
                        showOfflineOverlay()
                        dismissSplash()
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // Gracefully recover if Android kills the WebView renderer under memory pressure
                isWebViewAlive = false
                if (view != null) {
                    runCatching {
                        val parent = view.parent as? ViewGroup
                        parent?.removeView(view)
                        view.destroy()
                    }
                }
                if (!isFinishing && !isDestroyed) {
                    showSnackbar(getString(R.string.msg_renderer_recovered))
                    recreate()
                }
                return true
            }
        }

        val transparentPoster = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        webView.webChromeClient = object : WebChromeClient() {
            override fun getDefaultVideoPoster(): Bitmap = transparentPoster

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                super.onProgressChanged(view, newProgress)
                if (isLibraryVisible || isSubscriptionsVisible || isFullscreen) {
                    binding.pageProgressBar.isVisible = false
                    return
                }
                binding.pageProgressBar.isVisible = newProgress in 1..99
                binding.pageProgressBar.setProgressCompat(newProgress, true)
                if (newProgress >= 30) {
                    dismissSplash()
                }
                if (newProgress >= 12 && !hasInjectedCurrentLoad) {
                    hasInjectedCurrentLoad = true
                    injectAdBlockAndCleanup()
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                val clean = title?.replace(Regex("\\s*-\\s*YouTube\\s*$"), "")?.trim().orEmpty()
                if (clean.isNotBlank() && YoutubeUrlHelper.isWatchableVideoUrl(currentVideoUrl)) {
                    currentVideoTitle = clean
                    recordCurrentVideoIfNeeded(currentVideoUrl, currentVideoTitle, currentVideoChannel)
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view == null) {
                    callback?.onCustomViewHidden()
                    return
                }
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                enterFullscreenMode(view)
            }

            override fun onHideCustomView() {
                exitFullscreenMode()
            }
        }
    }

    private fun safeEvalJs(script: String, callback: ((String?) -> Unit)? = null) {
        if (!isWebViewAlive || isFinishing || isDestroyed) return
        runCatching {
            binding.webView.evaluateJavascript(script, callback)
        }
    }

    private fun injectAdBlockAndCleanup() {
        val script = adBlockEngine.buildInjectionScript(
            isDarkTheme = isDarkModeActive(),
            settings = repository.appSettings.value
        )
        safeEvalJs(script)
        syncSubscriptionsToWebView()
        if (::miniPlayerController.isInitialized && miniPlayerController.isActive) {
            safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
        }
        if (isLandscapeWatch) {
            safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(true))
        }
        if (::landscapeZoomController.isInitialized && landscapeZoomController.isActive) {
            landscapeZoomController.refreshFillScale()
        }
    }

    private fun syncSettingsToWebView() {
        safeEvalJs(adBlockEngine.buildSyncSettingsScript(repository.appSettings.value))
        syncSubscriptionsToWebView()
    }

    private fun syncSubscriptionsToWebView() {
        safeEvalJs(adBlockEngine.buildSyncSubscriptionsScript(subscribedChannelKeys))
    }

    private fun setupLandscapeZoom() {
        landscapeZoomController = LandscapeZoomController(
            binding = binding.landscapeZoomHud,
            onApplyZoomToWeb = { scale, panNormX, panNormY, animated ->
                safeEvalJs(adBlockEngine.buildSetVideoZoomScript(scale, panNormX, panNormY, animated))
            },
            onQueryFillScale = { callback ->
                safeEvalJs(adBlockEngine.buildQueryZoomFillScaleScript()) { raw ->
                    val cleaned = raw?.trim()?.trim('"')
                    val parsed = cleaned?.toFloatOrNull() ?: 1.25f
                    callback(parsed)
                }
            }
        )
        landscapeZoomController.setup()

        landscapeGestureController = LandscapeGestureController(
            context = this,
            window = window,
            binding = binding.landscapeGestureHud
        )

        val touchListener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() {
                landscapeZoomController.onSurfaceTouched()
            }

            override fun onPinchScale(scaleFactor: Float) {
                landscapeZoomController.applyPinchScaleFactor(scaleFactor)
            }

            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) {
                landscapeZoomController.applyPanDelta(deltaNormX, deltaNormY)
            }

            override fun onGestureEnd() {
                landscapeZoomController.onGestureEnd()
            }

            override fun onBrightnessGestureStart() {
                landscapeGestureController.beginBrightnessGesture()
            }

            override fun onBrightnessGestureDelta(deltaNorm: Float) {
                landscapeGestureController.adjustBrightnessBy(deltaNorm)
            }

            override fun onVolumeGestureStart() {
                landscapeGestureController.beginVolumeGesture()
            }

            override fun onVolumeGestureDelta(deltaNorm: Float) {
                landscapeGestureController.adjustVolumeBy(deltaNorm)
            }

            override fun onMediaGestureEnd() {
                landscapeGestureController.onGestureEnd()
            }
        }
        binding.fullscreenContainer.listener = touchListener
        binding.fullscreenContainer.currentScaleProvider = { landscapeZoomController.scale }
        binding.watchZoomContainer.listener = touchListener
        binding.watchZoomContainer.currentScaleProvider = { landscapeZoomController.scale }
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefreshLayout.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.yt_red)
        )
        binding.swipeRefreshLayout.setProgressBackgroundColorSchemeColor(
            ContextCompat.getColor(this, R.color.yt_surface_elevated)
        )
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            binding.webView.scrollY > 2 ||
                !isSwipeAllowedFromJs ||
                isFullscreen ||
                isLandscapeWatch ||
                !repository.appSettings.value.swipeRefreshEnabled
        }
        binding.swipeRefreshLayout.setOnRefreshListener {
            if (!repository.appSettings.value.swipeRefreshEnabled) {
                binding.swipeRefreshLayout.isRefreshing = false
                return@setOnRefreshListener
            }
            if (isNetworkAvailable()) {
                binding.offlineOverlay.root.isVisible = false
                binding.webView.reload()
            } else {
                binding.swipeRefreshLayout.isRefreshing = false
                showOfflineOverlay()
            }
        }
    }

    private fun setupMiniPlayer() {
        miniPlayerController = MiniPlayerController(
            activity = this,
            binding = binding.miniPlayer,
            adBlockEngine = adBlockEngine,
            repository = repository,
            userAgent = MOBILE_CHROME_USER_AGENT,
            isDarkMode = { isDarkModeActive() },
            onExpandVideo = { url, resumeSec ->
                val id = YoutubeUrlHelper.extractVideoId(url)
                lastAutoResumedVideoId = id
                pendingExplicitResumeSec = 0
                showWebViewContent(animate = true)
                selectBottomNavProgrammatically(R.id.nav_home)
                val target = if (resumeSec > 1) "$url&t=${resumeSec}s" else url
                loadUrlInWebView(target)
            },
            onSaveProgress = { url, posSec, durSec ->
                lifecycleScope.launch {
                    repository.savePlaybackProgress(url, posSec, durSec)
                }
            },
            onStateChanged = { active, playing ->
                val activeChanged = active != wasMiniActiveForBridge
                val playingChanged = isMiniPlayerPlaying != playing
                if (!active) {
                    isMainWatchHandoffActive = false
                    mainHandler.removeCallbacks(handoffSafetyRunnable)
                }
                if (activeChanged) {
                    wasMiniActiveForBridge = active
                    if (!active || !isMainWatchHandoffActive) {
                        safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(active))
                    }
                }
                if (playingChanged || activeChanged) {
                    isMiniPlayerPlaying = playing
                    updateKeepScreenOnFlag()
                    updateSystemPipParams()
                }
            },
            onHandoffVideoReady = {
                finishWatchToMiniHandoff()
            }
        )
        miniPlayerController.setup()
    }

    private fun isCurrentlyOnWatchPage(): Boolean {
        val webUrl = if (isWebViewAlive) binding.webView.url else null
        return !isLibraryVisible &&
            !isSubscriptionsVisible &&
            !isFullscreen &&
            YoutubeUrlHelper.detectRoute(webUrl ?: currentVideoUrl) == AppRoute.WATCH &&
            YoutubeUrlHelper.isWatchableVideoUrl(webUrl ?: currentVideoUrl)
    }

    private fun minimizeCurrentVideoAndRun(afterNavigate: () -> Unit) {
        if (!isWebViewAlive || isFinishing || isDestroyed) {
            afterNavigate()
            return
        }
        val watchUrl = binding.webView.url?.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) }
            ?: currentVideoUrl
        val wasPlayingHint = isVideoPlaying

        runCatching {
            // Read current playback position WITHOUT pausing main video so audio stays continuous during handoff
            binding.webView.evaluateJavascript(
                adBlockEngine.buildPauseAndSnapshotScript(pauseImmediately = false)
            ) { raw ->
                if (isFinishing || isDestroyed) return@evaluateJavascript
                var shouldMinimize = wasPlayingHint
                var startSec = 0
                if (!raw.isNullOrBlank() && raw != "null") {
                    runCatching {
                        val unwrapped = if (raw.startsWith("\"")) {
                            JSONObject("{\"v\":$raw}").getString("v")
                        } else {
                            raw
                        }
                        val obj = JSONObject(unwrapped)
                        val hasVideo = obj.optBoolean("hasVideo", false)
                        val playing = obj.optBoolean("playing", false)
                        val ended = obj.optBoolean("ended", false)
                        startSec = obj.optInt("time", 0).coerceAtLeast(0)
                        shouldMinimize = hasVideo && !ended && (playing || startSec > 0 || wasPlayingHint)
                    }
                }
                if (startSec >= 5 && YoutubeUrlHelper.isWatchableVideoUrl(watchUrl)) {
                    lifecycleScope.launch {
                        repository.savePlaybackProgress(watchUrl, startSec, 0)
                    }
                }
                if (shouldMinimize && YoutubeUrlHelper.isWatchableVideoUrl(watchUrl)) {
                    suppressMiniAutoCloseUntilMs = System.currentTimeMillis() + 1500L
                    isVideoPlaying = false
                    isMainWatchHandoffActive = true
                    handoffSnapshotSec = startSec
                    handoffStartedAtMs = System.currentTimeMillis()
                    mainHandler.removeCallbacks(handoffSafetyRunnable)
                    mainHandler.postDelayed(handoffSafetyRunnable, 1400L)
                    updateSystemPipParams()
                    miniPlayerController.show(
                        videoUrl = watchUrl,
                        startSeconds = startSec,
                        startHandoffMuted = true
                    )
                }
                afterNavigate()
            }
        }.onFailure {
            afterNavigate()
        }
    }

    private fun finishWatchToMiniHandoff() {
        if (!isMainWatchHandoffActive) return
        isMainWatchHandoffActive = false
        mainHandler.removeCallbacks(handoffSafetyRunnable)
        val elapsedSec = ((System.currentTimeMillis() - handoffStartedAtMs) / 1000L).toInt().coerceIn(0, 4)
        val syncSec = if (handoffSnapshotSec > 0) handoffSnapshotSec + elapsedSec else -1
        if (::miniPlayerController.isInitialized && miniPlayerController.isActive) {
            miniPlayerController.completeHandoff(syncSeconds = syncSec)
        }
        safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
    }

    private fun setupTopHeader() {
        binding.headerBrandContainer.setOnClickListener {
            showWebViewContent(animate = false)
            selectBottomNavProgrammatically(R.id.nav_home)
            if (YoutubeUrlHelper.detectRoute(binding.webView.url) != AppRoute.HOME) {
                loadUrlInWebView(YoutubeUrlHelper.HOME_URL)
            } else {
                safeEvalJs("window.scrollTo({top:0,behavior:'smooth'});")
            }
        }
        binding.btnHeaderBack.setOnClickListener {
            onBackPressedDispatcher.onBackPressed()
        }
        binding.btnHeaderSearch.setOnClickListener {
            openSearchOverlay(initialQuery = "")
        }
        binding.headerSearchPill.setOnClickListener {
            openSearchOverlay(initialQuery = lastSearchQuery)
        }
        binding.btnHeaderClearSearch.setOnClickListener {
            openSearchOverlay(initialQuery = "")
        }
    }

    private fun setupSearchOverlay() {
        searchSuggestionAdapter = SearchSuggestionAdapter(
            onSelect = { query -> submitSearchQuery(query) },
            onRemoveHistory = { query ->
                repository.removeSearchQuery(query)
                renderSearchSuggestions(binding.searchOverlay.etSearchQuery.text?.toString().orEmpty())
            },
            onInsertSuggestion = { query ->
                binding.searchOverlay.etSearchQuery.setText(query)
                binding.searchOverlay.etSearchQuery.setSelection(query.length)
            }
        )
        binding.searchOverlay.rvSearchSuggestions.layoutManager = LinearLayoutManager(this)
        binding.searchOverlay.rvSearchSuggestions.adapter = searchSuggestionAdapter

        binding.searchOverlay.btnSearchBack.setOnClickListener {
            closeSearchOverlay()
        }
        binding.searchOverlay.btnSearchClear.setOnClickListener {
            binding.searchOverlay.etSearchQuery.setText("")
            liveSuggestions = emptyList()
            renderSearchSuggestions("")
            showKeyboard(binding.searchOverlay.etSearchQuery)
        }
        binding.searchOverlay.etSearchQuery.doAfterTextChanged { editable ->
            val q = editable?.toString().orEmpty()
            binding.searchOverlay.btnSearchClear.isVisible = q.isNotEmpty()
            renderSearchSuggestions(q)
            scheduleLiveSuggestionsFetch(q)
        }
        binding.searchOverlay.etSearchQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                val query = binding.searchOverlay.etSearchQuery.text?.toString().orEmpty()
                if (query.isNotBlank()) {
                    submitSearchQuery(query)
                }
                true
            } else {
                false
            }
        }
    }

    private fun openSearchOverlay(initialQuery: String) {
        isSearchOverlayVisible = true
        binding.searchOverlay.root.isVisible = true
        binding.searchOverlay.etSearchQuery.setText(initialQuery)
        binding.searchOverlay.etSearchQuery.setSelection(initialQuery.length)
        binding.searchOverlay.btnSearchClear.isVisible = initialQuery.isNotEmpty()
        renderSearchSuggestions(initialQuery)
        if (initialQuery.isNotBlank()) {
            scheduleLiveSuggestionsFetch(initialQuery)
        } else {
            liveSuggestions = emptyList()
        }
        binding.searchOverlay.etSearchQuery.requestFocus()
        showKeyboard(binding.searchOverlay.etSearchQuery)
    }

    private fun closeSearchOverlay() {
        if (!isSearchOverlayVisible) return
        isSearchOverlayVisible = false
        searchFetchJob?.cancel()
        hideKeyboard(binding.searchOverlay.etSearchQuery)
        binding.searchOverlay.root.isVisible = false
    }

    private fun scheduleLiveSuggestionsFetch(query: String) {
        searchFetchJob?.cancel()
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            liveSuggestions = emptyList()
            renderSearchSuggestions("")
            return
        }
        searchFetchJob = lifecycleScope.launch {
            delay(180L)
            val fetched = SearchSuggestionsFetcher.fetchSuggestions(trimmed)
            liveSuggestions = fetched
            renderSearchSuggestions(binding.searchOverlay.etSearchQuery.text?.toString().orEmpty())
        }
    }

    private fun renderSearchSuggestions(rawQuery: String) {
        val trimmed = rawQuery.trim()
        val history = repository.searchHistoryFlow.value
        val items = ArrayList<SearchSuggestionItem>()

        if (trimmed.isEmpty()) {
            history.forEach { items.add(SearchSuggestionItem(query = it, isHistory = true)) }
        } else {
            val matchingHistory = history.filter { it.contains(trimmed, ignoreCase = true) }.take(6)
            val seen = HashSet<String>()
            matchingHistory.forEach {
                seen.add(it.lowercase())
                items.add(SearchSuggestionItem(query = it, isHistory = true))
            }
            liveSuggestions.forEach { suggestion ->
                if (seen.add(suggestion.lowercase())) {
                    items.add(SearchSuggestionItem(query = suggestion, isHistory = false))
                }
            }
        }

        searchSuggestionAdapter.submitList(items)
        binding.searchOverlay.searchEmptyState.isVisible = trimmed.isEmpty() && items.isEmpty()
    }

    private fun submitSearchQuery(rawQuery: String) {
        val clean = rawQuery.trim().replace(Regex("\\s+"), " ")
        if (clean.isBlank()) return
        lastSearchQuery = clean
        repository.addSearchQuery(clean)
        closeSearchOverlay()
        val onWatch = isCurrentlyOnWatchPage()
        val navigate = {
            showWebViewContent(animate = false)
            selectBottomNavProgrammatically(R.id.nav_home)
            loadUrlInWebView(YoutubeUrlHelper.SEARCH_URL + Uri.encode(clean))
        }
        if (onWatch) minimizeCurrentVideoAndRun(navigate) else navigate()
    }

    private fun showKeyboard(view: View) {
        view.postDelayed({
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
        }, 60L)
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    private fun setupBottomNavigation() {
        binding.bottomNavigation.setOnItemSelectedListener { item ->
            if (suppressNavSelection) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.nav_home -> {
                    val onWatch = isCurrentlyOnWatchPage()
                    val action = {
                        showWebViewContent(animate = true)
                        if (YoutubeUrlHelper.detectRoute(binding.webView.url) != AppRoute.HOME) {
                            loadUrlInWebView(YoutubeUrlHelper.HOME_URL)
                        } else {
                            safeEvalJs("window.scrollTo({top:0,behavior:'smooth'});")
                        }
                    }
                    if (onWatch) minimizeCurrentVideoAndRun(action) else action()
                    true
                }
                R.id.nav_shorts -> {
                    miniPlayerController.close(animate = false)
                    showWebViewContent(animate = true)
                    loadUrlInWebView(YoutubeUrlHelper.SHORTS_URL)
                    true
                }
                R.id.nav_subscriptions -> {
                    val onWatch = isCurrentlyOnWatchPage()
                    val action: () -> Unit = {
                        showSubscriptionsContent(animate = true)
                    }
                    if (onWatch) minimizeCurrentVideoAndRun(action) else action()
                    true
                }
                R.id.nav_library -> {
                    val onWatch = isCurrentlyOnWatchPage()
                    val action: () -> Unit = {
                        showLibraryContent(animate = true)
                    }
                    if (onWatch) minimizeCurrentVideoAndRun(action) else action()
                    true
                }
                else -> false
            }
        }
    }

    private fun setupIncognitoBanner() {
        binding.btnExitIncognito.setOnClickListener {
            repository.setIncognitoModeEnabled(false)
            showSnackbar(getString(R.string.msg_incognito_off))
        }
    }

    private fun setupOfflineOverlay() {
        binding.offlineOverlay.btnRetryConnection.setOnClickListener {
            if (isNetworkAvailable()) {
                hasMainFrameError = false
                binding.offlineOverlay.root.isVisible = false
                binding.swipeRefreshLayout.isVisible = true
                val target = binding.webView.url?.takeIf { it.startsWith("http") } ?: YoutubeUrlHelper.HOME_URL
                loadUrlInWebView(target)
            } else {
                showSnackbar(getString(R.string.offline_title))
            }
        }

        binding.offlineOverlay.btnOfflineOpenLibrary.setOnClickListener {
            selectBottomNavProgrammatically(R.id.nav_library)
            showLibraryContent(animate = true)
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSearchOverlayVisible) {
                    closeSearchOverlay()
                    return
                }
                if (isFullscreen) {
                    exitFullscreenMode()
                    return
                }
                if (isLibraryVisible || isSubscriptionsVisible) {
                    showWebViewContent(animate = true)
                    syncBottomNavWithUrl(binding.webView.url)
                    return
                }
                if (isCurrentlyOnWatchPage()) {
                    minimizeCurrentVideoAndRun {
                        if (isWebViewAlive && binding.webView.canGoBack()) {
                            binding.webView.goBack()
                        } else {
                            loadUrlInWebView(YoutubeUrlHelper.HOME_URL)
                        }
                    }
                    return
                }
                if (isWebViewAlive && binding.webView.canGoBack()) {
                    binding.webView.goBack()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackPressedAt < 2000L) {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                } else {
                    lastBackPressedAt = now
                    showSnackbar(getString(R.string.msg_exit_hint))
                }
            }
        })
    }

    private fun registerNetworkMonitor() {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        connectivityManager = cm
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                mainHandler.post {
                    if (hasMainFrameError && !isLibraryVisible && !isSubscriptionsVisible && !isFinishing && !isDestroyed) {
                        hasMainFrameError = false
                        showSnackbar(getString(R.string.msg_connection_restored))
                        val target = binding.webView.url?.takeIf { it.startsWith("http") }
                            ?: YoutubeUrlHelper.HOME_URL
                        loadUrlInWebView(target)
                    }
                }
            }
        }
        networkCallback = callback
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
        }
    }

    private fun observeSettings() {
        lifecycleScope.launch {
            repository.subscriptionsFlow.collectLatest { channels ->
                subscribedChannelKeys = channels.map { it.channelKey }
                syncSubscriptionsToWebView()
            }
        }
        lifecycleScope.launch {
            repository.searchHistoryFlow.collectLatest {
                if (isSearchOverlayVisible) {
                    renderSearchSuggestions(binding.searchOverlay.etSearchQuery.text?.toString().orEmpty())
                }
            }
        }
        lifecycleScope.launch {
            var lastIncognito = repository.appSettings.value.incognitoModeEnabled
            repository.appSettings.collectLatest { settings ->
                adBlockEngine.isEnabled = settings.adBlockEnabled
                applyAppSettingsToUi(settings)
                syncSettingsToWebView()
                if (settings.incognitoModeEnabled != lastIncognito) {
                    lastIncognito = settings.incognitoModeEnabled
                    CookieManager.getInstance().setAcceptThirdPartyCookies(
                        binding.webView,
                        !settings.incognitoModeEnabled
                    )
                    showSnackbar(
                        getString(
                            if (settings.incognitoModeEnabled) R.string.msg_incognito_on
                            else R.string.msg_incognito_off
                        )
                    )
                }
            }
        }
    }

    private fun applyAppSettingsToUi(settings: AppSettings) {
        val immersive = isFullscreen || isLandscapeWatch || isInPipModeSafe()
        binding.incognitoBanner.isVisible =
            settings.incognitoModeEnabled && !immersive
        binding.swipeRefreshLayout.isEnabled =
            settings.swipeRefreshEnabled && !isLibraryVisible && !isSubscriptionsVisible && !isFullscreen && !isLandscapeWatch
        binding.bottomNavigation.menu.findItem(R.id.nav_shorts)?.isVisible =
            !settings.hideShortsEnabled
        updateKeepScreenOnFlag()
    }

    private fun updateKeepScreenOnFlag() {
        val shouldKeepOn =
            repository.appSettings.value.keepScreenOnEnabled &&
                (isVideoPlaying || isMiniPlayerPlaying || isFullscreen || isLandscapeWatch)
        if (shouldKeepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncUiForUrl(url: String) {
        currentVideoUrl = url
        val route = YoutubeUrlHelper.detectRoute(url)
        val isWatchable = YoutubeUrlHelper.isWatchableVideoUrl(url)

        if (isMainWatchHandoffActive && route != AppRoute.WATCH) {
            finishWatchToMiniHandoff()
        }

        // Close mini-player automatically if the user starts watching a new video or Shorts
        if (::miniPlayerController.isInitialized &&
            miniPlayerController.isActive &&
            System.currentTimeMillis() >= suppressMiniAutoCloseUntilMs
        ) {
            val newVideoId = YoutubeUrlHelper.extractVideoId(url)
            if (route == AppRoute.SHORTS ||
                (isWatchable && newVideoId != null && newVideoId != miniPlayerController.activeVideoId)
            ) {
                wasMiniActiveForBridge = false
                safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(false))
                miniPlayerController.close(animate = false)
            }
        }

        if (!isLibraryVisible && !isSubscriptionsVisible) {
            syncBottomNavWithUrl(url)
        }
        updateLandscapeWatchState()
        updateTopHeaderForUrl(url)
    }

    private fun updateTopHeaderForUrl(url: String?) {
        if (!::binding.isInitialized) return
        if (isLibraryVisible || isSubscriptionsVisible || isFullscreen || isLandscapeWatch || isInPipModeSafe()) {
            binding.topHeaderBar.isVisible = false
            return
        }
        val route = YoutubeUrlHelper.detectRoute(url)
        when (route) {
            AppRoute.HOME -> {
                binding.topHeaderBar.isVisible = true
                binding.btnHeaderBack.isVisible = false
                binding.headerBrandContainer.isVisible = true
                binding.headerSearchPill.isVisible = false
                binding.headerSpacer.isVisible = true
                binding.btnHeaderSearch.isVisible = true
            }
            AppRoute.SEARCH -> {
                val query = runCatching { Uri.parse(url).getQueryParameter("search_query") }
                    .getOrNull()
                    .orEmpty()
                if (query.isNotBlank()) lastSearchQuery = query
                binding.topHeaderBar.isVisible = true
                binding.btnHeaderBack.isVisible = true
                binding.headerBrandContainer.isVisible = false
                binding.headerSearchPill.isVisible = true
                binding.tvHeaderSearchQuery.text = query.ifBlank { lastSearchQuery }
                binding.headerSpacer.isVisible = false
                binding.btnHeaderSearch.isVisible = false
            }
            AppRoute.WATCH, AppRoute.SHORTS -> {
                binding.topHeaderBar.isVisible = false
            }
            AppRoute.OTHER -> {
                binding.topHeaderBar.isVisible = true
                binding.btnHeaderBack.isVisible = true
                binding.headerBrandContainer.isVisible = false
                binding.headerSearchPill.isVisible = false
                binding.headerSpacer.isVisible = true
                binding.btnHeaderSearch.isVisible = true
            }
        }
    }

    private fun syncBottomNavWithUrl(url: String?) {
        val hideShorts = repository.appSettings.value.hideShortsEnabled
        val targetId = when (YoutubeUrlHelper.detectRoute(url)) {
            AppRoute.SHORTS -> if (hideShorts) R.id.nav_home else R.id.nav_shorts
            else -> R.id.nav_home
        }
        selectBottomNavProgrammatically(targetId)
    }

    private fun selectBottomNavProgrammatically(menuItemId: Int) {
        if (binding.bottomNavigation.selectedItemId == menuItemId) return
        suppressNavSelection = true
        binding.bottomNavigation.selectedItemId = menuItemId
        suppressNavSelection = false
    }

    private fun recordCurrentVideoIfNeeded(url: String, title: String, channelName: String) {
        val settings = repository.appSettings.value
        if (settings.pauseHistoryEnabled || settings.incognitoModeEnabled) return
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        val hasRealTitle = title.isNotBlank() && !title.equals("YouTube", ignoreCase = true)
        if (videoId == lastHistoryVideoId && !hasRealTitle) return
        lastHistoryVideoId = videoId
        lifecycleScope.launch {
            repository.recordWatchHistory(url, title, channelName)
        }
    }

    private fun loadUrlInWebView(url: String) {
        if (!isWebViewAlive) return
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        val regionized = YoutubeUrlHelper.applyRegionParam(
            normalized,
            repository.appSettings.value.preferredRegionCode
        )
        binding.offlineOverlay.root.isVisible = false
        binding.swipeRefreshLayout.isVisible = true
        binding.webView.loadUrl(regionized)
    }

    private fun showWebViewContent(animate: Boolean) {
        val wasOverlay = isLibraryVisible || isSubscriptionsVisible
        val wasLibrary = isLibraryVisible
        val wasSubs = isSubscriptionsVisible
        isLibraryVisible = false
        isSubscriptionsVisible = false
        binding.swipeRefreshLayout.isEnabled =
            repository.appSettings.value.swipeRefreshEnabled && !isFullscreen

        if (animate && wasOverlay) {
            if (wasLibrary) {
                binding.libraryContainer.animate().alpha(0f).setDuration(120L).withEndAction {
                    binding.libraryContainer.isVisible = false
                    binding.libraryContainer.alpha = 1f
                }.start()
            } else {
                binding.libraryContainer.isVisible = false
            }
            if (wasSubs) {
                binding.subscriptionsContainer.animate().alpha(0f).setDuration(120L).withEndAction {
                    binding.subscriptionsContainer.isVisible = false
                    binding.subscriptionsContainer.alpha = 1f
                }.start()
            } else {
                binding.subscriptionsContainer.isVisible = false
            }
            val targetView = if (hasMainFrameError) binding.offlineOverlay.root else binding.swipeRefreshLayout
            targetView.alpha = 0f
            targetView.isVisible = true
            targetView.animate().alpha(1f).setDuration(150L).start()
        } else {
            binding.libraryContainer.isVisible = false
            binding.subscriptionsContainer.isVisible = false
            binding.swipeRefreshLayout.isVisible = !hasMainFrameError
            binding.offlineOverlay.root.isVisible = hasMainFrameError
        }
        updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
    }

    private fun showLibraryContent(animate: Boolean) {
        val wasLibrary = isLibraryVisible
        isLibraryVisible = true
        isSubscriptionsVisible = false
        updateLandscapeWatchState()
        binding.subscriptionsContainer.isVisible = false
        binding.subscriptionsContainer.alpha = 1f
        binding.topHeaderBar.isVisible = false
        binding.swipeRefreshLayout.isEnabled = false
        binding.pageProgressBar.isVisible = false

        if (animate && !wasLibrary) {
            binding.swipeRefreshLayout.isVisible = false
            binding.offlineOverlay.root.isVisible = false
            binding.libraryContainer.alpha = 0f
            binding.libraryContainer.isVisible = true
            binding.libraryContainer.animate().alpha(1f).setDuration(150L).start()
        } else {
            binding.libraryContainer.alpha = 1f
            binding.libraryContainer.isVisible = true
            binding.swipeRefreshLayout.isVisible = false
            binding.offlineOverlay.root.isVisible = false
        }
    }

    private fun showSubscriptionsContent(animate: Boolean) {
        val wasSubs = isSubscriptionsVisible
        isSubscriptionsVisible = true
        isLibraryVisible = false
        updateLandscapeWatchState()
        binding.libraryContainer.isVisible = false
        binding.libraryContainer.alpha = 1f
        binding.topHeaderBar.isVisible = false
        binding.swipeRefreshLayout.isEnabled = false
        binding.pageProgressBar.isVisible = false

        if (animate && !wasSubs) {
            binding.swipeRefreshLayout.isVisible = false
            binding.offlineOverlay.root.isVisible = false
            binding.subscriptionsContainer.alpha = 0f
            binding.subscriptionsContainer.isVisible = true
            binding.subscriptionsContainer.animate().alpha(1f).setDuration(150L).start()
        } else {
            binding.subscriptionsContainer.alpha = 1f
            binding.subscriptionsContainer.isVisible = true
            binding.swipeRefreshLayout.isVisible = false
            binding.offlineOverlay.root.isVisible = false
        }
        (supportFragmentManager.findFragmentByTag(SubscriptionsFragment.TAG) as? SubscriptionsFragment)
            ?.refreshIfNeeded()
    }

    private fun showOfflineOverlay() {
        if (isLibraryVisible || isSubscriptionsVisible) return
        binding.swipeRefreshLayout.isVisible = false
        binding.offlineOverlay.root.isVisible = true
    }

    private fun dismissSplash() {
        if (splashDismissed || isFinishing || isDestroyed) return
        splashDismissed = true
        mainHandler.removeCallbacks(splashFallbackRunnable)
        binding.splashOverlay.root.animate()
            .alpha(0f)
            .setDuration(220L)
            .withEndAction {
                if (!isFinishing && !isDestroyed) {
                    binding.splashOverlay.root.isVisible = false
                    mainHandler.postDelayed({
                        if (!isFinishing && !isDestroyed && ::miniPlayerController.isInitialized) {
                            miniPlayerController.prewarm()
                        }
                    }, 300L)
                }
            }
            .start()
    }

    private fun enterFullscreenMode(view: View) {
        isFullscreen = true
        updateLandscapeWatchState()
        binding.fullscreenContainer.removeAllViews()
        binding.fullscreenContainer.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        binding.fullscreenContainer.isVisible = true
        binding.topHeaderBar.isVisible = false
        binding.bottomNavigation.isVisible = false
        binding.navDivider.isVisible = false
        binding.pageProgressBar.isVisible = false
        binding.incognitoBanner.isVisible = false
        binding.swipeRefreshLayout.isEnabled = false
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.close(animate = false)
            miniPlayerController.setHiddenByChrome(true)
        }

        val controller = WindowCompat.getInsetsController(window, binding.fullscreenContainer)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        updateKeepScreenOnFlag()
        ViewCompat.requestApplyInsets(binding.rootContainer)
        syncZoomControllerAvailability(showHudImmediately = true)
    }

    private fun exitFullscreenMode() {
        if (!isFullscreen) return
        isFullscreen = false
        suppressLandscapeWatchUntilMs = System.currentTimeMillis() + 700L
        binding.fullscreenContainer.isVisible = false
        binding.fullscreenContainer.removeAllViews()
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        updateLandscapeWatchState()

        if (!isLandscapeWatch) {
            binding.bottomNavigation.isVisible = !isInPipModeSafe()
            binding.navDivider.isVisible = !isInPipModeSafe()
            binding.incognitoBanner.isVisible =
                repository.appSettings.value.incognitoModeEnabled && !isInPipModeSafe()
            binding.swipeRefreshLayout.isEnabled =
                repository.appSettings.value.swipeRefreshEnabled && !isLibraryVisible && !isSubscriptionsVisible
            val controller = WindowCompat.getInsetsController(window, binding.rootContainer)
            controller.show(WindowInsetsCompat.Type.systemBars())
            applySystemBarAppearance()
        }
        updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.setHiddenByChrome(isInPipModeSafe())
        }

        updateKeepScreenOnFlag()
        ViewCompat.requestApplyInsets(binding.rootContainer)
        syncZoomControllerAvailability(showHudImmediately = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
        if (newConfig.orientation != Configuration.ORIENTATION_LANDSCAPE) {
            suppressLandscapeWatchUntilMs = 0L
        }
        updateLandscapeWatchState(newConfig.orientation)
        if (isFullscreen && ::landscapeZoomController.isInitialized) {
            landscapeZoomController.refreshFillScale()
        }
    }

    private fun updateLandscapeWatchState(orientation: Int = resources.configuration.orientation) {
        if (!::binding.isInitialized) return
        val onWatch = YoutubeUrlHelper.detectRoute(currentVideoUrl) == AppRoute.WATCH &&
            YoutubeUrlHelper.isWatchableVideoUrl(currentVideoUrl)
        val suppressed = System.currentTimeMillis() < suppressLandscapeWatchUntilMs
        val next = !isFullscreen &&
            !suppressed &&
            !isInPipModeSafe() &&
            !isLibraryVisible &&
            !isSubscriptionsVisible &&
            orientation == Configuration.ORIENTATION_LANDSCAPE &&
            onWatch

        if (next != isLandscapeWatch) {
            isLandscapeWatch = next
            safeEvalJs(adBlockEngine.buildSetLandscapeWatchScript(next))
            val controller = WindowCompat.getInsetsController(window, binding.rootContainer)
            if (next) {
                binding.topHeaderBar.isVisible = false
                binding.bottomNavigation.isVisible = false
                binding.navDivider.isVisible = false
                binding.incognitoBanner.isVisible = false
                binding.swipeRefreshLayout.isEnabled = false
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else if (!isFullscreen && !isInPipModeSafe()) {
                binding.bottomNavigation.isVisible = true
                binding.navDivider.isVisible = true
                binding.incognitoBanner.isVisible = repository.appSettings.value.incognitoModeEnabled
                binding.swipeRefreshLayout.isEnabled =
                    repository.appSettings.value.swipeRefreshEnabled && !isLibraryVisible && !isSubscriptionsVisible
                updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
                controller.show(WindowInsetsCompat.Type.systemBars())
                applySystemBarAppearance()
            }
            updateKeepScreenOnFlag()
            ViewCompat.requestApplyInsets(binding.rootContainer)
        }
        syncZoomControllerAvailability(showHudImmediately = next && !isFullscreen)
    }

    private fun syncZoomControllerAvailability(showHudImmediately: Boolean = false) {
        if (!::landscapeZoomController.isInitialized) return
        val inPip = isInPipModeSafe()
        val allowFullscreenZoom = isFullscreen && !inPip
        val allowWatchZoom = isLandscapeWatch && !isFullscreen && !inPip
        binding.fullscreenContainer.zoomEnabled = allowFullscreenZoom
        binding.fullscreenContainer.landscapeGesturesEnabled = allowFullscreenZoom
        binding.watchZoomContainer.zoomEnabled = allowWatchZoom
        binding.watchZoomContainer.landscapeGesturesEnabled = allowWatchZoom

        if (allowFullscreenZoom || allowWatchZoom) {
            landscapeZoomController.activate(showHudImmediately = showHudImmediately)
        } else if (!isFullscreen && !isLandscapeWatch || inPip) {
            landscapeZoomController.deactivate(resetZoom = true)
            if (::landscapeGestureController.isInitialized) {
                landscapeGestureController.resetBrightnessOverrideOnPortrait()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        val miniActive = ::miniPlayerController.isInitialized && miniPlayerController.isActive
        val keepAliveForPip = isInPipModeSafe() || enteringPipMode || shouldAutoEnterSystemPip()
        if (keepAliveForPip) {
            if (!miniActive && isWebViewAlive) {
                binding.webView.setKeepPlayingInBackground(true)
                binding.webView.onResume()
                safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
            } else if (miniActive && isWebViewAlive && !isMainWatchHandoffActive) {
                binding.webView.onPause()
            }
        } else if (isWebViewAlive) {
            binding.webView.onPause()
        }
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.onPause(keepAliveForPip)
        }
    }

    override fun onResume() {
        super.onResume()
        enteringPipMode = false
        if (isWebViewAlive) {
            binding.webView.onResume()
        }
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.onResume()
        }
        updateKeepScreenOnFlag()
        updateSystemPipParams()
    }

    override fun onStop() {
        super.onStop()
        if (!isInPipModeSafe() && !enteringPipMode) {
            if (isWebViewAlive) {
                binding.webView.onPause()
            }
            if (::miniPlayerController.isInitialized) {
                miniPlayerController.forcePause()
            }
        }
        runCatching { CookieManager.getInstance().flush() }
    }

    private fun shouldAutoEnterSystemPip(): Boolean {
        val miniWantsPip = ::miniPlayerController.isInitialized && miniPlayerController.shouldKeepPlayingInPip
        return repository.appSettings.value.autoPipEnabled && (
            (isVideoPlaying && !isLibraryVisible && !isSubscriptionsVisible) ||
                isFullscreen ||
                isMiniPlayerPlaying ||
                miniWantsPip
            )
    }

    private fun createPipRemoteAction(
        iconRes: Int,
        labelRes: Int,
        controlType: Int,
        requestCode: Int
    ): RemoteAction {
        val intent = Intent(ACTION_PIP_CONTROL)
            .setPackage(packageName)
            .putExtra(EXTRA_PIP_CONTROL_TYPE, controlType)
        val pendingIntent = PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val label = getString(labelRes)
        return RemoteAction(
            Icon.createWithResource(this, iconRes),
            label,
            label,
            pendingIntent
        )
    }

    private fun buildSystemPipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val miniActive = ::miniPlayerController.isInitialized && miniPlayerController.isActive
        val activePlaying = if (miniActive) miniPlayerController.isPlaying else isVideoPlaying
        val actions = listOf(
            createPipRemoteAction(
                iconRes = R.drawable.ic_replay_10,
                labelRes = R.string.cd_mini_player_rewind_10,
                controlType = PIP_CONTROL_REWIND,
                requestCode = 101
            ),
            createPipRemoteAction(
                iconRes = if (activePlaying) R.drawable.ic_pause else R.drawable.ic_play_arrow,
                labelRes = if (activePlaying) R.string.cd_mini_player_pause else R.string.cd_mini_player_play,
                controlType = PIP_CONTROL_PLAY_PAUSE,
                requestCode = 102
            ),
            createPipRemoteAction(
                iconRes = R.drawable.ic_forward_10,
                labelRes = R.string.cd_mini_player_forward_10,
                controlType = PIP_CONTROL_FORWARD,
                requestCode = 103
            )
        )
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(Rational(16, 9))
            .setActions(actions)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(shouldAutoEnterSystemPip())
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    private fun updateSystemPipParams() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !isFinishing && !isDestroyed) {
            val miniActive = ::miniPlayerController.isInitialized && miniPlayerController.isActive
            val activePlaying = if (miniActive) miniPlayerController.isPlaying else isVideoPlaying
            val autoEnter = shouldAutoEnterSystemPip()
            val sig = "$autoEnter|$activePlaying|$miniActive|${isInPipModeSafe()}"
            if (sig == lastPipParamsSignature) return
            lastPipParamsSignature = sig
            buildSystemPipParams()?.let { params ->
                runCatching { setPictureInPictureParams(params) }
            }
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (shouldAutoEnterSystemPip()) {
            val miniActive = ::miniPlayerController.isInitialized && miniPlayerController.isActive
            if (miniActive) {
                miniPlayerController.notifyEnteringPip()
            } else {
                if (isWebViewAlive) binding.webView.setKeepPlayingInBackground(true)
                safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
            }
            enterPipModeIfSupported()
        }
    }

    private fun enterPipModeIfSupported() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            enteringPipMode = true
            val params = buildSystemPipParams() ?: run {
                enteringPipMode = false
                return
            }
            val entered = runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
            if (!entered) {
                enteringPipMode = false
            }
        } else {
            showSnackbar(getString(R.string.msg_pip_unavailable))
        }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (!isInPictureInPictureMode) {
            enteringPipMode = false
        }

        val miniActive = ::miniPlayerController.isInitialized && miniPlayerController.isActive
        val hideChrome = isInPictureInPictureMode || isFullscreen || isLandscapeWatch
        binding.bottomNavigation.isVisible = !hideChrome
        binding.navDivider.isVisible = !hideChrome
        binding.incognitoBanner.isVisible =
            !hideChrome && repository.appSettings.value.incognitoModeEnabled
        binding.pageProgressBar.isVisible = false
        binding.pipWatchProgress.isVisible = isInPictureInPictureMode && !miniActive

        if (isInPictureInPictureMode) {
            closeSearchOverlay()
            binding.topHeaderBar.isVisible = false
            binding.libraryContainer.isVisible = false
            binding.subscriptionsContainer.isVisible = false
            binding.offlineOverlay.root.isVisible = false
            syncZoomControllerAvailability(showHudImmediately = false)
            if (miniActive) {
                binding.swipeRefreshLayout.isVisible = false
                miniPlayerController.setSystemPipMode(true)
            } else {
                binding.swipeRefreshLayout.isVisible = !isFullscreen
                if (isWebViewAlive) {
                    binding.webView.setKeepPlayingInBackground(true)
                    binding.webView.onResume()
                }
                safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
            }
            updateSystemPipParams()
        } else {
            if (!miniActive) {
                if (isWebViewAlive) binding.webView.setKeepPlayingInBackground(false)
                safeEvalJs(adBlockEngine.buildSetPipModeScript(false))
            } else {
                miniPlayerController.setSystemPipMode(false)
            }
            binding.libraryContainer.isVisible = isLibraryVisible
            binding.subscriptionsContainer.isVisible = isSubscriptionsVisible
            val showingOverlay = isLibraryVisible || isSubscriptionsVisible
            binding.swipeRefreshLayout.isVisible = !showingOverlay && !hasMainFrameError
            binding.offlineOverlay.root.isVisible = !showingOverlay && hasMainFrameError
            updateLandscapeWatchState()
            updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
            updateSystemPipParams()
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun isInPipModeSafe(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = connectivityManager
            ?: (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
            ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun shareLink(url: String, title: String) {
        val shareUrl = YoutubeUrlHelper.buildShareUrl(url)
        val shareText = if (title.isNotBlank()) "$title\n$shareUrl" else shareUrl
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, title.ifBlank { getString(R.string.app_name) })
            putExtra(Intent.EXTRA_TEXT, shareText)
        }
        runCatching {
            startActivity(Intent.createChooser(shareIntent, getString(R.string.action_share)))
        }.onFailure {
            showSnackbar(getString(R.string.msg_external_link_error))
        }
    }

    private fun openExternalLink(uri: Uri) {
        val intent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        runCatching { startActivity(intent) }.onFailure {
            showSnackbar(getString(R.string.msg_external_link_error))
        }
    }

    private fun showDownloadQualitySheet(url: String, title: String, channelName: String) {
        if (!YoutubeUrlHelper.isWatchableVideoUrl(url)) {
            showSnackbar(getString(R.string.msg_no_active_video))
            return
        }
        if (supportFragmentManager.findFragmentByTag(DownloadQualityBottomSheet.TAG) == null) {
            DownloadQualityBottomSheet.newInstance(url, title, channelName)
                .show(supportFragmentManager, DownloadQualityBottomSheet.TAG)
        }
    }

    private fun openInOfficialYoutubeApp(url: String) {
        val targetUrl = YoutubeUrlHelper.buildShareUrl(url)
        val youtubeIntent = Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)).apply {
            setPackage("com.google.android.youtube")
        }
        runCatching {
            startActivity(youtubeIntent)
        }.onFailure {
            showSnackbar(getString(R.string.msg_youtube_app_not_found))
        }
    }

    private fun showSnackbar(message: String) {
        if (isFinishing || isDestroyed) return
        val anchor = if (binding.bottomNavigation.isVisible) binding.bottomNavigation else null
        Snackbar.make(binding.rootContainer, message, Snackbar.LENGTH_SHORT).apply {
            if (anchor != null) setAnchorView(anchor)
        }.show()
    }

    // --- WebBridge.BridgeListener ---

    override fun onPlaybackStateChanged(isPlaying: Boolean) {
        if (isVideoPlaying == isPlaying) return
        isVideoPlaying = isPlaying
        updateKeepScreenOnFlag()
        updateSystemPipParams()
    }

    override fun onVideoMetaUpdated(url: String, title: String, channelName: String) {
        currentVideoUrl = url
        if (title.isNotBlank()) currentVideoTitle = title
        if (channelName.isNotBlank()) currentVideoChannel = channelName
        if (YoutubeUrlHelper.isWatchableVideoUrl(url)) {
            recordCurrentVideoIfNeeded(url, currentVideoTitle, currentVideoChannel)
            maybeAutoResumeVideo(url)
        }
    }

    override fun onRouteChanged(url: String) {
        val route = YoutubeUrlHelper.detectRoute(url)
        if (route == AppRoute.WATCH) {
            val newId = YoutubeUrlHelper.extractVideoId(url)
            if (newId != null && newId != lastAutoResumedVideoId) {
                maybeAutoResumeVideo(url)
            }
        } else {
            lastAutoResumedVideoId = null
        }
        syncUiForUrl(url)
    }

    override fun onPlaybackProgress(url: String, positionSec: Int, durationSec: Int) {
        if (durationSec > 0) {
            val permille = ((positionSec.toLong() * 1000L) / durationSec.toLong()).toInt().coerceIn(0, 1000)
            binding.pipWatchProgress.progress = permille
        }
        lifecycleScope.launch {
            repository.savePlaybackProgress(url, positionSec, durationSec)
        }
    }

    private fun maybeAutoResumeVideo(url: String) {
        if (YoutubeUrlHelper.detectRoute(url) != AppRoute.WATCH) return
        val videoId = YoutubeUrlHelper.extractVideoId(url) ?: return
        if (videoId == lastAutoResumedVideoId) return
        lastAutoResumedVideoId = videoId

        val explicitSec = pendingExplicitResumeSec
        pendingExplicitResumeSec = 0

        lifecycleScope.launch {
            val resumeSec = if (explicitSec > 1) explicitSec else repository.getResumePositionSec(url)
            if (resumeSec >= 5) {
                applySeekWithRetry(url, resumeSec, attemptsLeft = 6, delayMs = 180L)
            }
        }
    }

    private fun applySeekWithRetry(url: String, targetSec: Int, attemptsLeft: Int, delayMs: Long = 280L) {
        if (!isWebViewAlive || isFinishing || isDestroyed || attemptsLeft <= 0) return
        val currentId = YoutubeUrlHelper.extractVideoId(binding.webView.url ?: currentVideoUrl)
        val targetId = YoutubeUrlHelper.extractVideoId(url)
        if (currentId == null || currentId != targetId) return

        mainHandler.postDelayed({
            if (!isWebViewAlive || isFinishing || isDestroyed) return@postDelayed
            safeEvalJs(adBlockEngine.buildSeekToScript(targetSec)) { res ->
                if (res != "true") {
                    applySeekWithRetry(url, targetSec, attemptsLeft - 1, delayMs = 280L)
                }
            }
        }, delayMs)
    }

    override fun onSwipeRefreshAllowedChanged(allowed: Boolean) {
        isSwipeAllowedFromJs = allowed
    }

    override fun onAdSkipped() {
        adBlockEngine.recordSkippedAd()
    }

    override fun onShareRequested(url: String, title: String) {
        shareLink(url, title)
    }

    override fun onDownloadRequested(url: String, title: String, channelName: String) {
        val targetUrl = url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) } ?: currentVideoUrl
        val resolvedTitle = title.ifBlank { currentVideoTitle }
        val resolvedChannel = channelName.ifBlank { currentVideoChannel }
        showDownloadQualitySheet(targetUrl, resolvedTitle, resolvedChannel)
    }

    override fun onSaveRequested(url: String, title: String, channelName: String) {
        val targetUrl = url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) } ?: currentVideoUrl
        val resolvedTitle = title.ifBlank { currentVideoTitle }
        val resolvedChannel = channelName.ifBlank { currentVideoChannel }
        if (!YoutubeUrlHelper.isWatchableVideoUrl(targetUrl)) {
            showSnackbar(getString(R.string.msg_no_active_video))
            return
        }
        lifecycleScope.launch {
            val saved = repository.toggleWatchLater(targetUrl, resolvedTitle, resolvedChannel)
            val msg = getString(if (saved) R.string.msg_added_watch_later else R.string.msg_removed_watch_later)
            val snackbar = Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_LONG)
            if (binding.bottomNavigation.isVisible) {
                snackbar.setAnchorView(binding.bottomNavigation)
            }
            if (saved) {
                snackbar.setAction(R.string.action_view) { openLibraryTab(LibraryTab.WATCH_LATER) }
            }
            snackbar.show()
        }
    }

    override fun onSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) {
        lifecycleScope.launch {
            val resolvedName = channelName.ifBlank { currentVideoChannel }.ifBlank { "YouTube Channel" }
            val subscribed = repository.toggleSubscription(resolvedName, channelUrl, avatarUrl)
            val msg = getString(
                if (subscribed) R.string.msg_subscribed_channel else R.string.msg_unsubscribed_channel,
                resolvedName
            )
            val snackbar = Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_LONG)
            if (binding.bottomNavigation.isVisible) {
                snackbar.setAnchorView(binding.bottomNavigation)
            }
            if (subscribed) {
                snackbar.setAction(R.string.action_view) { openSubscriptionsScreen() }
            }
            snackbar.show()
        }
    }

    private fun openLibraryTab(tab: LibraryTab) {
        val navigate = {
            selectBottomNavProgrammatically(R.id.nav_library)
            showLibraryContent(animate = true)
            (supportFragmentManager.findFragmentByTag(LibraryFragment.TAG) as? LibraryFragment)
                ?.selectTab(tab)
        }
        if (isCurrentlyOnWatchPage()) {
            minimizeCurrentVideoAndRun { navigate() }
        } else {
            navigate()
        }
    }

    private fun openSubscriptionsScreen() {
        val navigate = {
            selectBottomNavProgrammatically(R.id.nav_subscriptions)
            showSubscriptionsContent(animate = true)
        }
        if (isCurrentlyOnWatchPage()) {
            minimizeCurrentVideoAndRun { navigate() }
        } else {
            navigate()
        }
    }

    // --- DownloadQualityBottomSheet.Host ---

    override fun getPreferredDownloadQuality(): String {
        return repository.getPreferredDownloadQuality()
    }

    override fun onDownloadQualityConfirmed(
        url: String,
        title: String,
        channelName: String,
        quality: String,
        openInYoutube: Boolean
    ) {
        repository.setPreferredDownloadQuality(quality)
        lifecycleScope.launch {
            repository.addToDownloads(url, title, channelName, quality)
            val snackbar = Snackbar.make(
                binding.rootContainer,
                getString(R.string.msg_saved_to_downloads_quality, quality),
                Snackbar.LENGTH_LONG
            )
            if (binding.bottomNavigation.isVisible) {
                snackbar.setAnchorView(binding.bottomNavigation)
            }
            snackbar.setAction(R.string.download_dialog_view_library) {
                openLibraryTab(LibraryTab.DOWNLOADS)
            }
            snackbar.show()
        }
        if (openInYoutube) {
            openInOfficialYoutubeApp(url)
        }
    }

    // --- LibraryFragment.Host ---

    override fun onOpenVideoFromLibrary(url: String) {
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.close(animate = false)
        }
        lastAutoResumedVideoId = null
        pendingExplicitResumeSec = 0
        showWebViewContent(animate = false)
        selectBottomNavProgrammatically(R.id.nav_home)
        loadUrlInWebView(url)
    }

    override fun onShareVideoFromLibrary(url: String, title: String) {
        shareLink(url, title)
    }

    override fun onOpenInYoutubeFromLibrary(url: String) {
        openInOfficialYoutubeApp(url)
    }

    override fun onResetAdBlockCounter() {
        adBlockEngine.resetBlockedCount()
    }

    override fun onOpenSettings() {
        if (supportFragmentManager.findFragmentByTag(SettingsBottomSheet.TAG) == null) {
            SettingsBottomSheet().show(supportFragmentManager, SettingsBottomSheet.TAG)
        }
    }

    // --- SubscriptionsFragment.Host ---

    override fun onOpenVideoFromSubscriptions(url: String) {
        onOpenVideoFromLibrary(url)
    }

    override fun onOpenChannelFromSubscriptions(channelUrl: String) {
        onOpenVideoFromLibrary(channelUrl)
    }

    override fun onOpenSearchFromSubscriptions() {
        openSearchOverlay(initialQuery = "")
    }

    // --- SettingsBottomSheet.Host & shared AdBlock callback ---

    override fun onAdBlockSettingChanged(enabled: Boolean) {
        adBlockEngine.isEnabled = enabled
        syncSettingsToWebView()
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.syncSettings()
        }
        if (isWebViewAlive) {
            binding.webView.reload()
        }
        showSnackbar(getString(R.string.msg_reload_to_apply))
    }

    override fun onSettingsUpdated(settings: AppSettings) {
        applyAppSettingsToUi(settings)
        syncSettingsToWebView()
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.syncSettings()
        }
    }

    override fun onRegionChanged(regionCode: String) {
        showSnackbar(getString(R.string.msg_region_updated))
        if (isWebViewAlive) {
            val base = YoutubeUrlHelper.HOME_URL
            binding.webView.loadUrl(YoutubeUrlHelper.applyRegionParam(base, regionCode))
        }
    }

    override fun onClearWebCacheRequested() {
        if (isWebViewAlive) {
            binding.webView.clearCache(true)
        }
        showSnackbar(getString(R.string.msg_cache_cleared))
    }

    override fun onSearchHistoryErased() {
        liveSuggestions = emptyList()
        if (isSearchOverlayVisible) {
            renderSearchSuggestions(binding.searchOverlay.etSearchQuery.text?.toString().orEmpty())
        }
        showSnackbar(getString(R.string.msg_search_history_erased))
    }

    override fun onSettingsReset() {
        applyAppSettingsToUi(repository.appSettings.value)
        syncSettingsToWebView()
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.syncSettings()
        }
        showSnackbar(getString(R.string.msg_settings_reset))
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(splashFallbackRunnable)
        mainHandler.removeCallbacks(handoffSafetyRunnable)
        if (isPipReceiverRegistered) {
            isPipReceiverRegistered = false
            runCatching { unregisterReceiver(pipActionReceiver) }
        }
        networkCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        if (::landscapeZoomController.isInitialized) {
            landscapeZoomController.deactivate(resetZoom = false)
        }
        if (::landscapeGestureController.isInitialized) {
            landscapeGestureController.release()
        }
        if (::miniPlayerController.isInitialized) {
            miniPlayerController.destroy()
        }
        if (isWebViewAlive) {
            isWebViewAlive = false
            runCatching {
                binding.webView.apply {
                    stopLoading()
                    removeJavascriptInterface(WebBridge.INTERFACE_NAME)
                    destroy()
                }
            }
        }
        super.onDestroy()
    }

    companion object {
        private const val ACTION_PIP_CONTROL = "com.example.tubelite.ACTION_PIP_CONTROL"
        private const val EXTRA_PIP_CONTROL_TYPE = "extra_pip_control_type"
        private const val PIP_CONTROL_REWIND = 1
        private const val PIP_CONTROL_PLAY_PAUSE = 2
        private const val PIP_CONTROL_FORWARD = 3
        private const val MOBILE_CHROME_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val STATE_LIBRARY_VISIBLE = "state_library_visible"
        private const val STATE_SUBSCRIPTIONS_VISIBLE = "state_subscriptions_visible"
        private const val STATE_CURRENT_URL = "state_current_url"
        private const val STATE_CURRENT_TITLE = "state_current_title"
        private const val STATE_CURRENT_CHANNEL = "state_current_channel"
        private val YOUTUBE_ORIGIN_RULES = setOf(
            "https://m.youtube.com",
            "https://youtube.com",
            "https://www.youtube.com",
            "https://music.youtube.com"
        )
    }
}
