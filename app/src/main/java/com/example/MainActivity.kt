package com.example

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.adblock.AdBlockEngine
import com.example.data.repository.AppSettings
import com.example.data.repository.LibraryRepository
import com.example.data.repository.LibraryTab
import com.example.data.repository.NotInterestedProfile
import com.example.databinding.ActivityMainBinding
import com.example.download.VideoDownloadService
import com.example.ui.card.CardActionBottomSheet
import com.example.ui.download.DownloadQualityBottomSheet
import com.example.ui.library.LibraryFragment
import com.example.ui.player.LandscapeGestureController
import com.example.ui.player.LandscapeLockController
import com.example.ui.player.LandscapeZoomController
import com.example.ui.player.WatchMiniPlayerController
import com.example.ui.player.WatchPlayerState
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

class MainActivity :
    AppCompatActivity(),
    WebBridge.BridgeListener,
    WatchMiniPlayerController.Host,
    LibraryFragment.Host,
    SubscriptionsFragment.Host,
    SettingsBottomSheet.Host,
    DownloadQualityBottomSheet.Host,
    CardActionBottomSheet.Host {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: LibraryRepository
    private lateinit var adBlockEngine: AdBlockEngine
    private lateinit var watchMiniPlayerController: WatchMiniPlayerController

    private val mainHandler = Handler(Looper.getMainLooper())

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isFullscreen = false
    private var isFullscreenFromWatch = false
    private var isLandscapeWatch = false
    private var isWatchFullscreenForced = false
    private var isLibraryVisible = false
    private var isSubscriptionsVisible = false
    private var isSearchOverlayVisible = false
    private var isVideoPlaying = false
    private var isVideoSettingsOpen = false
    private var wasLandscapeLockAvailable = false
    private var hasControlsSyncFromWeb = false
    private var lastWebControlsVisible = true
    private var pendingFillScaleRefreshRunnable: Runnable? = null
    private lateinit var landscapeZoomController: LandscapeZoomController
    private lateinit var landscapeGestureController: LandscapeGestureController
    private lateinit var landscapeLockController: LandscapeLockController
    private var enteringPipMode = false
    private var pendingPipExitDecision = false
    private var suppressLandscapeWatchUntilMs: Long = 0L
    private var isSwipeAllowedFromJs = true
    private var hasMainFrameError = false
    private var suppressNavSelection = false
    private var isWebViewAlive = false
    private var hasInjectedCurrentLoad = false
    private var lastPipParamsSignature: String? = null
    private var isBrowseLoadingOverlayShown = false

    private val commitHideBrowseOverlayRunnable = Runnable {
        hideBrowseLoadingOverlay(animate = true)
    }
    private val safetyHideBrowseOverlayRunnable = Runnable {
        hideBrowseLoadingOverlay(animate = true)
    }

    private var currentVideoUrl: String = YoutubeUrlHelper.HOME_URL
    private var currentVideoTitle: String = ""
    private var currentVideoChannel: String = ""
    private var lastSearchQuery: String = ""
    private var lastHistoryVideoId: String? = null
    private var lastAutoResumedVideoId: String? = null
    private var pendingExplicitResumeSec: Int = 0
    private var lastBackPressedAt: Long = 0L
    private var subscribedChannelKeys: List<String> = emptyList()
    private var notInterestedProfile: NotInterestedProfile = NotInterestedProfile()
    private lateinit var searchSuggestionAdapter: SearchSuggestionAdapter
    private var searchFetchJob: Job? = null
    private var liveSuggestions: List<String> = emptyList()

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var isPipReceiverRegistered = false
    private var lastDbProgressSaveAtMs: Long = 0L
    private var lastDbProgressVideoKey: String = ""
    private var hasPromptedNotificationPermission = false
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != ACTION_PIP_CONTROL) return
            val controlType = intent.getIntExtra(EXTRA_PIP_CONTROL_TYPE, -1)
            val watchActive = isWatchActive()
            when (controlType) {
                PIP_CONTROL_REWIND -> {
                    if (watchActive) {
                        watchMiniPlayerController.seekBy(-10)
                    } else {
                        safeEvalJs(adBlockEngine.buildMainSeekByScript(-10))
                    }
                }
                PIP_CONTROL_PLAY_PAUSE -> {
                    if (watchActive) {
                        watchMiniPlayerController.togglePlayPause()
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
                    if (watchActive) {
                        watchMiniPlayerController.seekBy(10)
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
        setupMiniPlayer()
        setupLandscapeZoom()
        setupTopHeader()
        setupSearchOverlay()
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

        val initialUrl = extractIncomingUrl(intent) ?: YoutubeUrlHelper.HOME_URL
        if (savedInstanceState != null) {
            binding.webView.restoreState(savedInstanceState)
            currentVideoUrl = savedInstanceState.getString(STATE_CURRENT_URL, initialUrl)
            currentVideoTitle = savedInstanceState.getString(STATE_CURRENT_TITLE, "")
            currentVideoChannel = savedInstanceState.getString(STATE_CURRENT_CHANNEL, "")
            isLibraryVisible = savedInstanceState.getBoolean(STATE_LIBRARY_VISIBLE, false)
            isSubscriptionsVisible = savedInstanceState.getBoolean(STATE_SUBSCRIPTIONS_VISIBLE, false)
        } else if (isNetworkAvailable()) {
            val initialRoute = YoutubeUrlHelper.detectRoute(initialUrl)
            if (initialRoute == AppRoute.WATCH && YoutubeUrlHelper.isWatchableVideoUrl(initialUrl)) {
                loadUrlInWebView(YoutubeUrlHelper.HOME_URL)
                watchMiniPlayerController.openVideo(initialUrl, startExpanded = true)
            } else {
                loadUrlInWebView(initialUrl)
            }
        } else {
            showOfflineOverlay()
        }

        if (isLibraryVisible) ensureLibraryFragment(commitNow = true)
        if (isSubscriptionsVisible) ensureSubscriptionsFragment(commitNow = true)

        applyAppSettingsToUi(repository.appSettings.value)
        syncBottomBarVisibility()
        syncRootContainerBackground()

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

        if (intent?.getBooleanExtra(VideoDownloadService.EXTRA_OPEN_DOWNLOADS_TAB, false) == true) {
            openLibraryTab(LibraryTab.DOWNLOADS)
        }

        Looper.myQueue().addIdleHandler {
            if (!isFinishing && !isDestroyed && ::watchMiniPlayerController.isInitialized) {
                watchMiniPlayerController.prewarm()
            }
            false
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(VideoDownloadService.EXTRA_OPEN_DOWNLOADS_TAB, false)) {
            openLibraryTab(LibraryTab.DOWNLOADS)
            return
        }
        extractIncomingUrl(intent)?.let { incoming ->
            val route = YoutubeUrlHelper.detectRoute(incoming)
            if (route == AppRoute.WATCH && YoutubeUrlHelper.isWatchableVideoUrl(incoming)) {
                showWebViewContent(animate = false)
                watchMiniPlayerController.openVideo(incoming, startExpanded = true)
            } else {
                if (route == AppRoute.SHORTS && isWatchActive()) {
                    watchMiniPlayerController.close(animate = false)
                } else if (isWatchExpanded()) {
                    watchMiniPlayerController.minimize(animate = true)
                }
                showWebViewContent(animate = false)
                loadUrlInWebView(incoming)
            }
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

    private fun syncBottomBarVisibility() {
        if (!::binding.isInitialized) return
        val hideBottomBar = isFullscreen || isLandscapeWatch || isInPipModeSafe() || isWatchExpanded()
        binding.bottomNavigation.isVisible = !hideBottomBar
        binding.navDivider.isVisible = !hideBottomBar
    }

    private fun syncRootContainerBackground() {
        if (!::binding.isInitialized) return
        val useBlackSurface = isFullscreen || isLandscapeWatch || isInPipModeSafe()
        binding.rootContainer.setBackgroundColor(
            if (useBlackSurface) Color.BLACK else ContextCompat.getColor(this, R.color.yt_bg)
        )
    }

    private fun applyWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, windowInsets ->
            if (isInPipModeSafe()) {
                binding.rootContainer.updatePadding(top = 0, left = 0, right = 0, bottom = 0)
                binding.bottomNavigation.updatePadding(bottom = 0)
            } else if (isFullscreen || isLandscapeWatch) {
                val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
                binding.rootContainer.updatePadding(
                    top = cutout.top,
                    left = cutout.left,
                    right = cutout.right,
                    bottom = cutout.bottom
                )
                binding.bottomNavigation.updatePadding(bottom = 0)
            } else {
                val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
                val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
                binding.rootContainer.updatePadding(
                    top = maxOf(systemBars.top, cutout.top),
                    left = maxOf(systemBars.left, cutout.left),
                    right = maxOf(systemBars.right, cutout.right),
                    bottom = 0
                )
                binding.bottomNavigation.updatePadding(bottom = systemBars.bottom)
                if (::watchMiniPlayerController.isInitialized) {
                    watchMiniPlayerController.updatePortraitBottomInset(systemBars.bottom)
                }
            }
            windowInsets
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.searchOverlay.root) { _, windowInsets ->
            val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            val extra = (16 * resources.displayMetrics.density).toInt()
            binding.searchOverlay.rvSearchSuggestions.updatePadding(
                bottom = ime.bottom.coerceAtLeast(systemBars.bottom) + extra
            )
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
        webView.setLayerType(View.LAYER_TYPE_NONE, null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, true)
            }
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(
            webView,
            !repository.appSettings.value.incognitoModeEnabled
        )
        WatchMiniPlayerController.syncYoutubeThemeCookie(cookieManager, isDarkModeActive())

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
            runCatching {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(webView.settings, isDarkModeActive())
            }
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    adBlockEngine.buildDocumentStartAdBlockScript(
                        initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                        isWatchContainer = false,
                        initialPlaybackInFeeds = repository.appSettings.value.playbackInFeedsEnabled,
                        isDarkTheme = isDarkModeActive()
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
                        watchMiniPlayerController.openVideo(
                            YoutubeUrlHelper.buildWatchUrl(extracted),
                            startExpanded = true
                        )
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
                    return true
                }

                if (repository.appSettings.value.hideShortsEnabled &&
                    host.endsWith("youtube.com") &&
                    path.startsWith("/shorts")
                ) {
                    val videoId = YoutubeUrlHelper.extractVideoId(url)
                    if (videoId != null) {
                        watchMiniPlayerController.openVideo(
                            YoutubeUrlHelper.buildWatchUrl(videoId),
                            startExpanded = true
                        )
                    } else {
                        loadUrlInWebView(YoutubeUrlHelper.HOME_URL)
                    }
                    return true
                }

                if (YoutubeUrlHelper.isInternalUrl(url)) {
                    val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
                    if (YoutubeUrlHelper.detectRoute(normalized) == AppRoute.WATCH &&
                        YoutubeUrlHelper.isWatchableVideoUrl(normalized)
                    ) {
                        watchMiniPlayerController.openVideo(normalized, startExpanded = true)
                        return true
                    }
                    return false
                }

                openExternalLink(uri)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                hasMainFrameError = false
                hasInjectedCurrentLoad = false
                if (isBrowseLoadingOverlayShown) {
                    mainHandler.removeCallbacks(safetyHideBrowseOverlayRunnable)
                    mainHandler.postDelayed(safetyHideBrowseOverlayRunnable, 1200L)
                }
                binding.pageProgressBar.isVisible =
                    !isLibraryVisible && !isSubscriptionsVisible && !isFullscreen && !isWatchExpanded() && !isBrowseLoadingOverlayShown
                binding.pageProgressBar.progress = 15
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    safeEvalJs(
                        adBlockEngine.buildDocumentStartAdBlockScript(
                            initialAdBlockEnabled = repository.appSettings.value.adBlockEnabled,
                            isWatchContainer = false,
                            initialPlaybackInFeeds = repository.appSettings.value.playbackInFeedsEnabled,
                            isDarkTheme = isDarkModeActive()
                        )
                    )
                }
                if (isWatchActive()) {
                    safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
                }
                if (!url.isNullOrBlank()) {
                    syncUiForUrl(url)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (!hasInjectedCurrentLoad) {
                    hasInjectedCurrentLoad = true
                    injectAdBlockAndCleanup()
                }
                if (isBrowseLoadingOverlayShown) {
                    mainHandler.removeCallbacks(commitHideBrowseOverlayRunnable)
                    mainHandler.postDelayed(commitHideBrowseOverlayRunnable, 110L)
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                binding.swipeRefreshLayout.isRefreshing = false
                binding.pageProgressBar.isVisible = false
                if (!hasMainFrameError) {
                    binding.offlineOverlay.root.isVisible = false
                    binding.swipeRefreshLayout.isVisible = true
                }
                if (!hasInjectedCurrentLoad) {
                    hasInjectedCurrentLoad = true
                    injectAdBlockAndCleanup()
                } else {
                    safeEvalJs("if (typeof window.__tubeliteSyncAll === 'function') window.__tubeliteSyncAll();")
                    syncSubscriptionsToWebView()
                    if (isWatchActive()) {
                        safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
                    }
                }
                if (!url.isNullOrBlank()) {
                    syncUiForUrl(url)
                }
                if (isBrowseLoadingOverlayShown) {
                    mainHandler.removeCallbacks(commitHideBrowseOverlayRunnable)
                    mainHandler.postDelayed(commitHideBrowseOverlayRunnable, 50L)
                }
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
                if (isLibraryVisible || isSubscriptionsVisible || isFullscreen || isWatchExpanded() || isBrowseLoadingOverlayShown) {
                    binding.pageProgressBar.isVisible = false
                    return
                }
                binding.pageProgressBar.isVisible = newProgress in 1..99
                binding.pageProgressBar.setProgressCompat(newProgress, true)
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
                isFullscreenFromWatch = false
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
            settings = repository.appSettings.value,
            isWatchWebView = false
        )
        safeEvalJs(script)
        syncSubscriptionsToWebView()
        syncNotInterestedProfileToWebView()
        if (isWatchActive()) {
            safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(true))
        }
        if (::landscapeZoomController.isInitialized && landscapeZoomController.isActive && isFullscreen) {
            landscapeZoomController.refreshFillScale()
        }
    }

    private fun syncSettingsToWebView() {
        safeEvalJs(adBlockEngine.buildSyncSettingsScript(repository.appSettings.value))
        syncSubscriptionsToWebView()
        syncNotInterestedProfileToWebView()
    }

    private fun syncSubscriptionsToWebView() {
        safeEvalJs(adBlockEngine.buildSyncSubscriptionsScript(subscribedChannelKeys))
    }

    private fun syncNotInterestedProfileToWebView() {
        safeEvalJs(adBlockEngine.buildSyncNotInterestedProfileScript(notInterestedProfile))
    }

    private fun applyZoomToCustomView(
        view: View,
        scale: Float,
        panNormX: Float,
        panNormY: Float,
        animated: Boolean
    ) {
        val targetView: View = if (view is ViewGroup && view.childCount == 1) {
            val child = view.getChildAt(0)
            if (child is android.view.SurfaceView || child is android.view.TextureView) child else view
        } else {
            view
        }
        if (targetView !== view) {
            view.animate().cancel()
            view.scaleX = 1f
            view.scaleY = 1f
            view.translationX = 0f
            view.translationY = 0f
        }
        val w = targetView.width.takeIf { it > 0 }
            ?: view.width.takeIf { it > 0 }
            ?: binding.fullscreenContainer.width
        val h = targetView.height.takeIf { it > 0 }
            ?: view.height.takeIf { it > 0 }
            ?: binding.fullscreenContainer.height
        val safeScale = scale.coerceIn(1.0f, 4.0f)
        val isIdentity = safeScale <= 1.005f && kotlin.math.abs(panNormX) <= 0.001f && kotlin.math.abs(panNormY) <= 0.001f
        targetView.pivotX = w * 0.5f
        targetView.pivotY = h * 0.5f
        val maxTx = ((w * safeScale - w) * 0.5f).coerceAtLeast(0f)
        val maxTy = ((h * safeScale - h) * 0.5f).coerceAtLeast(0f)
        val tx = if (isIdentity) 0f else (panNormX * w).coerceIn(-maxTx, maxTx)
        val ty = if (isIdentity) 0f else (panNormY * h).coerceIn(-maxTy, maxTy)
        targetView.animate().cancel()
        if (animated) {
            targetView.animate()
                .scaleX(safeScale)
                .scaleY(safeScale)
                .translationX(tx)
                .translationY(ty)
                .setDuration(170L)
                .start()
        } else {
            targetView.scaleX = safeScale
            targetView.scaleY = safeScale
            targetView.translationX = tx
            targetView.translationY = ty
        }
    }

    private fun setupLandscapeZoom() {
        landscapeZoomController = LandscapeZoomController(
            binding = binding.landscapeZoomHud,
            onApplyZoomToWeb = { scale, panNormX, panNormY, animated ->
                val cv = customView
                if (isFullscreen && cv != null) {
                    applyZoomToCustomView(cv, scale, panNormX, panNormY, animated)
                }
                if (isWatchActive() && (isLandscapeWatch || isFullscreenFromWatch)) {
                    watchMiniPlayerController.applyZoomToWeb(scale, panNormX, panNormY, animated)
                } else {
                    safeEvalJs(adBlockEngine.buildSetVideoZoomScript(scale, panNormX, panNormY, animated))
                }
            },
            onQueryFillScale = { callback ->
                if (isWatchActive() && (isLandscapeWatch || isFullscreenFromWatch)) {
                    watchMiniPlayerController.queryZoomFillScale(callback)
                } else {
                    safeEvalJs(adBlockEngine.buildQueryZoomFillScaleScript()) { raw ->
                        val cleaned = raw?.trim()?.trim('"')
                        val parsed = cleaned?.toFloatOrNull() ?: 1.25f
                        callback(parsed)
                    }
                }
            }
        )
        landscapeZoomController.setup()

        landscapeGestureController = LandscapeGestureController(
            context = this,
            window = window,
            brightnessBinding = binding.brightnessVerticalHud,
            volumeBinding = binding.volumeVerticalHud,
            seekPreviewPill = binding.tvSeekPreviewPill
        )

        landscapeLockController = LandscapeLockController(
            lockButton = binding.btnLandscapeLock,
            lockShield = binding.landscapeLockShield,
            onLockChanged = { locked -> onLandscapeLockChanged(locked) }
        )
        landscapeLockController.setup()

        val touchListener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() {
                if (!isVideoSettingsOpen && (isLandscapeWatch || isFullscreen) && !isInPipModeSafe() &&
                    !landscapeLockController.isLocked && !hasControlsSyncFromWeb
                ) {
                    landscapeLockController.toggleButtonVisibility()
                }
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
                if (::landscapeLockController.isInitialized) {
                    landscapeLockController.hideButtonImmediately()
                }
                landscapeGestureController.beginBrightnessGesture()
            }

            override fun onBrightnessGestureDelta(deltaNorm: Float) {
                landscapeGestureController.adjustBrightnessBy(deltaNorm)
            }

            override fun onVolumeGestureStart() {
                if (::landscapeLockController.isInitialized) {
                    landscapeLockController.hideButtonImmediately()
                }
                landscapeGestureController.beginVolumeGesture()
            }

            override fun onVolumeGestureDelta(deltaNorm: Float) {
                landscapeGestureController.adjustVolumeBy(deltaNorm)
            }

            override fun onMediaGestureEnd() {
                landscapeGestureController.onGestureEnd()
            }

            override fun onSeekGestureStart() {
                if (::landscapeLockController.isInitialized) {
                    landscapeLockController.hideButtonImmediately()
                }
                if (isWatchActive()) {
                    val sessionId = landscapeGestureController.beginSeekGesture(
                        cachedSec = watchMiniPlayerController.getCurrentTimeSec(),
                        cachedDurationSec = watchMiniPlayerController.getDurationSec(),
                        anchorIsLive = false
                    )
                    watchMiniPlayerController.beginNativeScrub { cur, dur ->
                        val deferredTarget = landscapeGestureController.updateSeekAnchor(sessionId, cur, dur)
                        if (deferredTarget != null) {
                            watchMiniPlayerController.endNativeScrub(deferredTarget)
                        }
                    }
                } else {
                    val sessionId = landscapeGestureController.beginSeekGesture(
                        cachedSec = 0,
                        cachedDurationSec = 0,
                        anchorIsLive = false
                    )
                    safeEvalJs(adBlockEngine.buildBeginNativeScrubScript()) { raw ->
                        val parts = raw?.trim()?.trim('"')?.split("|")
                        val cur = parts?.getOrNull(0)?.toIntOrNull() ?: 0
                        val dur = parts?.getOrNull(1)?.toIntOrNull() ?: 0
                        val deferredTarget = landscapeGestureController.updateSeekAnchor(sessionId, cur, dur)
                        if (deferredTarget != null) {
                            safeEvalJs(adBlockEngine.buildEndNativeScrubScript(deferredTarget))
                        }
                    }
                }
            }

            override fun onSeekGestureDelta(totalDxNorm: Float) {
                landscapeGestureController.adjustSeekBy(totalDxNorm)
            }

            override fun onSeekGestureEnd(commit: Boolean) {
                val targetSec = landscapeGestureController.finishSeekGesture(commit)
                if (isWatchActive()) {
                    watchMiniPlayerController.endNativeScrub(targetSec)
                } else {
                    safeEvalJs(adBlockEngine.buildEndNativeScrubScript(targetSec))
                }
            }

            override fun onPortraitMinimizeStart() {
                watchMiniPlayerController.startInteractivePortraitMinimize()
            }

            override fun onPortraitMinimizeDrag(totalDyPx: Float) {
                watchMiniPlayerController.updateInteractivePortraitMinimize(totalDyPx)
            }

            override fun onPortraitMinimizeEnd(totalDyPx: Float, velocityY: Float) {
                watchMiniPlayerController.finishInteractivePortraitMinimize(totalDyPx, velocityY)
            }
        }
        binding.fullscreenContainer.listener = touchListener
        binding.fullscreenContainer.currentScaleProvider = { landscapeZoomController.scale }
        binding.fullscreenContainer.fillScaleProvider = { landscapeZoomController.fillScale }
        watchMiniPlayerController.zoomContainer.listener = touchListener
        watchMiniPlayerController.zoomContainer.currentScaleProvider = { landscapeZoomController.scale }
        watchMiniPlayerController.zoomContainer.fillScaleProvider = { landscapeZoomController.fillScale }
    }

    private fun scheduleFillScaleRefresh(delayMs: Long = 180L) {
        pendingFillScaleRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingFillScaleRefreshRunnable = null
            if (!isFinishing && !isDestroyed && (isFullscreen || isLandscapeWatch) &&
                ::landscapeZoomController.isInitialized && landscapeZoomController.isActive
            ) {
                landscapeZoomController.refreshFillScale()
            }
        }
        pendingFillScaleRefreshRunnable = runnable
        mainHandler.postDelayed(runnable, delayMs)
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefreshLayout.setColorSchemeColors(
            ContextCompat.getColor(this, R.color.yt_red)
        )
        binding.swipeRefreshLayout.setProgressBackgroundColorSchemeColor(
            ContextCompat.getColor(this, R.color.yt_surface)
        )
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            binding.webView.scrollY > 2 ||
                !isSwipeAllowedFromJs ||
                isFullscreen ||
                isLandscapeWatch ||
                isWatchExpanded() ||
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
        watchMiniPlayerController = WatchMiniPlayerController(
            activity = this,
            rootContainer = binding.rootContainer,
            navDivider = binding.navDivider,
            binding = binding.miniPlayer,
            adBlockEngine = adBlockEngine,
            repository = repository,
            userAgent = MOBILE_CHROME_USER_AGENT,
            isDarkMode = { isDarkModeActive() },
            subscribedKeysProvider = { subscribedChannelKeys },
            notInterestedProfileProvider = { notInterestedProfile },
            host = this
        )
        watchMiniPlayerController.setup()
    }

    private fun isWatchActive(): Boolean =
        ::watchMiniPlayerController.isInitialized && watchMiniPlayerController.isActive

    private fun isWatchExpanded(): Boolean =
        ::watchMiniPlayerController.isInitialized && watchMiniPlayerController.isExpanded

    private fun setupTopHeader() {
        binding.headerBrandContainer.setOnClickListener {
            if (isWatchExpanded()) {
                watchMiniPlayerController.minimize(animate = true)
            }
            showWebViewContent(animate = false)
            selectBottomNavProgrammatically(R.id.nav_home)
            if (YoutubeUrlHelper.detectRoute(binding.webView.url) != AppRoute.HOME) {
                navigateUrlSmoothly(YoutubeUrlHelper.HOME_URL)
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
        binding.searchOverlay.rvSearchSuggestions.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            setHasFixedSize(true)
            setItemViewCacheSize(20)
            itemAnimator = null
            adapter = searchSuggestionAdapter
        }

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
        val overlayRoot = binding.searchOverlay.root
        overlayRoot.animate().cancel()
        if (!overlayRoot.isVisible) {
            overlayRoot.alpha = 0f
            overlayRoot.isVisible = true
            overlayRoot.animate()
                .alpha(1f)
                .setDuration(120L)
                .start()
        } else {
            overlayRoot.alpha = 1f
        }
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

    private fun closeSearchOverlay(animate: Boolean = true) {
        if (!isSearchOverlayVisible) return
        isSearchOverlayVisible = false
        searchFetchJob?.cancel()
        hideKeyboard(binding.searchOverlay.etSearchQuery)
        val overlayRoot = binding.searchOverlay.root
        overlayRoot.animate().cancel()
        if (!animate || !overlayRoot.isVisible) {
            overlayRoot.isVisible = false
            overlayRoot.alpha = 1f
            return
        }
        overlayRoot.animate()
            .alpha(0f)
            .setDuration(110L)
            .withEndAction {
                if (!isSearchOverlayVisible) {
                    overlayRoot.isVisible = false
                    overlayRoot.alpha = 1f
                }
            }
            .start()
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
        val targetSearchUrl = YoutubeUrlHelper.SEARCH_URL + Uri.encode(clean)
        repository.addSearchQuery(clean)
        if (isWatchExpanded()) {
            watchMiniPlayerController.minimize(animate = true)
        }
        showWebViewContent(animate = false)
        selectBottomNavProgrammatically(R.id.nav_home)
        updateTopHeaderForUrl(targetSearchUrl)
        navigateUrlSmoothly(targetSearchUrl)
        closeSearchOverlay()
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
                    if (isWatchExpanded()) {
                        watchMiniPlayerController.minimize(animate = true)
                    }
                    showWebViewContent(animate = true)
                    if (YoutubeUrlHelper.detectRoute(binding.webView.url) != AppRoute.HOME) {
                        navigateUrlSmoothly(YoutubeUrlHelper.HOME_URL)
                    } else {
                        safeEvalJs("window.scrollTo({top:0,behavior:'smooth'});")
                    }
                    true
                }
                R.id.nav_shorts -> {
                    watchMiniPlayerController.close(animate = false)
                    showWebViewContent(animate = true)
                    navigateUrlSmoothly(YoutubeUrlHelper.SHORTS_URL)
                    true
                }
                R.id.nav_subscriptions -> {
                    if (isWatchExpanded()) {
                        watchMiniPlayerController.minimize(animate = true)
                    }
                    showSubscriptionsContent(animate = true)
                    true
                }
                R.id.nav_library -> {
                    if (isWatchExpanded()) {
                        watchMiniPlayerController.minimize(animate = true)
                    }
                    showLibraryContent(animate = true)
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
                if (::landscapeLockController.isInitialized && landscapeLockController.isLocked) {
                    landscapeLockController.showButtonTemporarily()
                    showSnackbar(getString(R.string.msg_screen_locked_hint))
                    return
                }
                if (isFullscreen) {
                    exitFullscreenMode()
                    return
                }
                if (isWatchFullscreenForced) {
                    watchMiniPlayerController.exitSimulatedFullscreen()
                    isWatchFullscreenForced = false
                    suppressLandscapeWatchUntilMs = System.currentTimeMillis() + 700L
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    updateLandscapeWatchState()
                    return
                }
                if (isWatchExpanded()) {
                    watchMiniPlayerController.minimize(animate = true)
                    return
                }
                if (isLibraryVisible || isSubscriptionsVisible) {
                    showWebViewContent(animate = true)
                    syncBottomNavWithUrl(binding.webView.url)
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
                if (::watchMiniPlayerController.isInitialized) {
                    watchMiniPlayerController.syncSubscriptions()
                }
            }
        }
        lifecycleScope.launch {
            repository.notInterestedProfileFlow.collectLatest { profile ->
                notInterestedProfile = profile
                syncNotInterestedProfileToWebView()
                if (::watchMiniPlayerController.isInitialized) {
                    watchMiniPlayerController.syncNotInterestedProfile()
                }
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
        val immersive = isFullscreen || isLandscapeWatch || isWatchExpanded() || isInPipModeSafe()
        binding.incognitoBanner.isVisible =
            settings.incognitoModeEnabled && !immersive
        binding.swipeRefreshLayout.isEnabled =
            settings.swipeRefreshEnabled && !isLibraryVisible && !isSubscriptionsVisible && !isFullscreen && !isLandscapeWatch && !isWatchExpanded()
        binding.bottomNavigation.menu.findItem(R.id.nav_shorts)?.isVisible =
            !settings.hideShortsEnabled
        syncBottomBarVisibility()
        syncRootContainerBackground()
        updateKeepScreenOnFlag()
    }

    private fun updateKeepScreenOnFlag() {
        val watchPlaying = isWatchActive() && watchMiniPlayerController.isPlaying
        val shouldKeepOn =
            repository.appSettings.value.keepScreenOnEnabled &&
                (watchPlaying || isVideoPlaying || isFullscreen || isLandscapeWatch)
        if (shouldKeepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun syncUiForUrl(url: String) {
        currentVideoUrl = url
        val route = YoutubeUrlHelper.detectRoute(url)

        if (route == AppRoute.SHORTS && isWatchActive()) {
            watchMiniPlayerController.close(animate = false)
        }

        if (!isLibraryVisible && !isSubscriptionsVisible) {
            syncBottomNavWithUrl(url)
        }
        updateLandscapeWatchState()
        updateTopHeaderForUrl(url)
    }

    private fun updateTopHeaderForUrl(url: String?) {
        if (!::binding.isInitialized) return
        if (isFullscreen || isInPipModeSafe()) {
            binding.topHeaderBar.visibility = View.GONE
            return
        }
        if (isLandscapeWatch) {
            binding.topHeaderBar.visibility = View.INVISIBLE
            return
        }
        if (isLibraryVisible || isSubscriptionsVisible) {
            binding.topHeaderBar.visibility = View.INVISIBLE
            return
        }
        if (isWatchExpanded()) {
            val routeBehind = YoutubeUrlHelper.detectRoute(url)
            binding.topHeaderBar.visibility = if (routeBehind == AppRoute.SHORTS) {
                View.GONE
            } else {
                View.INVISIBLE
            }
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
            AppRoute.WATCH -> {
                binding.topHeaderBar.visibility = View.INVISIBLE
            }
            AppRoute.SHORTS -> {
                binding.topHeaderBar.visibility = View.GONE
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

    private fun showBrowseLoadingOverlay() {
        if (isLibraryVisible || isSubscriptionsVisible || isFullscreen || isWatchExpanded()) return
        mainHandler.removeCallbacks(commitHideBrowseOverlayRunnable)
        mainHandler.removeCallbacks(safetyHideBrowseOverlayRunnable)
        val overlay = binding.browseLoadingOverlay
        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.isVisible = true
        isBrowseLoadingOverlayShown = true
        mainHandler.postDelayed(safetyHideBrowseOverlayRunnable, 1200L)
    }

    private fun hideBrowseLoadingOverlay(animate: Boolean) {
        mainHandler.removeCallbacks(commitHideBrowseOverlayRunnable)
        mainHandler.removeCallbacks(safetyHideBrowseOverlayRunnable)
        val overlay = binding.browseLoadingOverlay
        overlay.animate().cancel()
        if (!isBrowseLoadingOverlayShown && !overlay.isVisible) return
        isBrowseLoadingOverlayShown = false
        if (!animate || !overlay.isVisible) {
            overlay.isVisible = false
            overlay.alpha = 1f
            return
        }
        overlay.animate()
            .alpha(0f)
            .setDuration(130L)
            .withEndAction {
                if (!isBrowseLoadingOverlayShown) {
                    overlay.isVisible = false
                    overlay.alpha = 1f
                }
            }
            .start()
    }

    private fun loadUrlInWebView(url: String) {
        if (!isWebViewAlive) return
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        val regionized = YoutubeUrlHelper.applyRegionParam(
            normalized,
            repository.appSettings.value.preferredRegionCode
        )
        binding.webView.alpha = 1f
        binding.offlineOverlay.root.isVisible = false
        binding.swipeRefreshLayout.isVisible = true
        showBrowseLoadingOverlay()
        binding.webView.loadUrl(regionized)
    }

    private fun navigateUrlSmoothly(url: String) {
        if (!isWebViewAlive) return
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        val regionized = YoutubeUrlHelper.applyRegionParam(
            normalized,
            repository.appSettings.value.preferredRegionCode
        )
        if (YoutubeUrlHelper.detectRoute(regionized) == AppRoute.SEARCH) {
            loadUrlInWebView(regionized)
            return
        }
        val currentLoaded = binding.webView.url
        if (!hasMainFrameError &&
            !currentLoaded.isNullOrBlank() &&
            currentLoaded.contains("youtube.com", ignoreCase = true) &&
            YoutubeUrlHelper.isInternalUrl(url)
        ) {
            binding.webView.alpha = 1f
            binding.offlineOverlay.root.isVisible = false
            binding.swipeRefreshLayout.isVisible = true
            safeEvalJs(adBlockEngine.buildNavigateSpaScript(regionized)) { handled ->
                if (isFinishing || isDestroyed || !isWebViewAlive) return@safeEvalJs
                if (handled == "true") {
                    syncUiForUrl(regionized)
                } else {
                    loadUrlInWebView(regionized)
                }
            }
        } else {
            loadUrlInWebView(regionized)
        }
    }

    private fun showWebViewContent(animate: Boolean) {
        isLibraryVisible = false
        isSubscriptionsVisible = false
        if (isWebViewAlive && !isWatchExpanded() && !isFullscreen) {
            binding.webView.onResume()
        }
        binding.swipeRefreshLayout.isEnabled =
            repository.appSettings.value.swipeRefreshEnabled && !isFullscreen && !isLandscapeWatch && !isWatchExpanded()

        binding.swipeRefreshLayout.alpha = 1f
        binding.swipeRefreshLayout.isVisible = !hasMainFrameError
        binding.offlineOverlay.root.isVisible = hasMainFrameError

        binding.libraryContainer.animate().cancel()
        binding.subscriptionsContainer.animate().cancel()
        if (animate && binding.libraryContainer.isVisible) {
            binding.libraryContainer.animate()
                .alpha(0f)
                .setDuration(120L)
                .withEndAction {
                    if (!isLibraryVisible) {
                        binding.libraryContainer.isVisible = false
                        binding.libraryContainer.alpha = 1f
                    }
                }
                .start()
        } else {
            binding.libraryContainer.isVisible = false
            binding.libraryContainer.alpha = 1f
        }
        if (animate && binding.subscriptionsContainer.isVisible) {
            binding.subscriptionsContainer.animate()
                .alpha(0f)
                .setDuration(120L)
                .withEndAction {
                    if (!isSubscriptionsVisible) {
                        binding.subscriptionsContainer.isVisible = false
                        binding.subscriptionsContainer.alpha = 1f
                    }
                }
                .start()
        } else {
            binding.subscriptionsContainer.isVisible = false
            binding.subscriptionsContainer.alpha = 1f
        }
        updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
    }

    private fun ensureLibraryFragment(commitNow: Boolean = true): LibraryFragment {
        val existing = supportFragmentManager.findFragmentByTag(LibraryFragment.TAG) as? LibraryFragment
        if (existing != null) return existing
        val fragment = LibraryFragment()
        val tx = supportFragmentManager.beginTransaction()
            .replace(R.id.libraryContainer, fragment, LibraryFragment.TAG)
        if (commitNow) tx.commitNow() else tx.commitAllowingStateLoss()
        return fragment
    }

    private fun ensureSubscriptionsFragment(commitNow: Boolean = true): SubscriptionsFragment {
        val existing = supportFragmentManager.findFragmentByTag(SubscriptionsFragment.TAG) as? SubscriptionsFragment
        if (existing != null) return existing
        val fragment = SubscriptionsFragment()
        val tx = supportFragmentManager.beginTransaction()
            .replace(R.id.subscriptionsContainer, fragment, SubscriptionsFragment.TAG)
        if (commitNow) tx.commitNow() else tx.commitAllowingStateLoss()
        return fragment
    }

    private fun showLibraryContent(animate: Boolean) {
        ensureLibraryFragment(commitNow = true)
        isLibraryVisible = true
        isSubscriptionsVisible = false
        if (isWebViewAlive && !isVideoPlaying && !isFullscreen) {
            binding.webView.onPause()
        }
        hideBrowseLoadingOverlay(animate = false)
        updateLandscapeWatchState()
        if (!isFullscreen && !isLandscapeWatch && !isInPipModeSafe()) {
            binding.topHeaderBar.visibility = View.INVISIBLE
        }
        binding.swipeRefreshLayout.isEnabled = false
        binding.swipeRefreshLayout.isVisible = !hasMainFrameError
        binding.swipeRefreshLayout.alpha = 1f
        binding.pageProgressBar.isVisible = false
        binding.offlineOverlay.root.isVisible = false

        val subsWasVisible = binding.subscriptionsContainer.isVisible
        binding.libraryContainer.animate().cancel()
        binding.subscriptionsContainer.animate().cancel()
        if (animate && !binding.libraryContainer.isVisible) {
            if (subsWasVisible) {
                binding.libraryContainer.alpha = 1f
                binding.libraryContainer.isVisible = true
                binding.subscriptionsContainer.animate()
                    .alpha(0f)
                    .setDuration(110L)
                    .withEndAction {
                        if (!isSubscriptionsVisible) {
                            binding.subscriptionsContainer.isVisible = false
                            binding.subscriptionsContainer.alpha = 1f
                        }
                    }
                    .start()
            } else {
                binding.subscriptionsContainer.isVisible = false
                binding.subscriptionsContainer.alpha = 1f
                binding.libraryContainer.alpha = 0f
                binding.libraryContainer.isVisible = true
                binding.libraryContainer.animate()
                    .alpha(1f)
                    .setDuration(120L)
                    .start()
            }
        } else {
            binding.subscriptionsContainer.isVisible = false
            binding.subscriptionsContainer.alpha = 1f
            binding.libraryContainer.alpha = 1f
            binding.libraryContainer.isVisible = true
        }
    }

    private fun showSubscriptionsContent(animate: Boolean) {
        val subsFragment = ensureSubscriptionsFragment(commitNow = true)
        isSubscriptionsVisible = true
        isLibraryVisible = false
        if (isWebViewAlive && !isVideoPlaying && !isFullscreen) {
            binding.webView.onPause()
        }
        hideBrowseLoadingOverlay(animate = false)
        updateLandscapeWatchState()
        if (!isFullscreen && !isLandscapeWatch && !isInPipModeSafe()) {
            binding.topHeaderBar.visibility = View.INVISIBLE
        }
        binding.swipeRefreshLayout.isEnabled = false
        binding.swipeRefreshLayout.isVisible = !hasMainFrameError
        binding.swipeRefreshLayout.alpha = 1f
        binding.pageProgressBar.isVisible = false
        binding.offlineOverlay.root.isVisible = false

        binding.libraryContainer.animate().cancel()
        binding.subscriptionsContainer.animate().cancel()
        if (animate && !binding.subscriptionsContainer.isVisible) {
            binding.subscriptionsContainer.alpha = 0f
            binding.subscriptionsContainer.isVisible = true
            binding.subscriptionsContainer.animate()
                .alpha(1f)
                .setDuration(120L)
                .withEndAction {
                    if (!isLibraryVisible) {
                        binding.libraryContainer.isVisible = false
                        binding.libraryContainer.alpha = 1f
                    }
                }
                .start()
        } else {
            binding.libraryContainer.isVisible = false
            binding.libraryContainer.alpha = 1f
            binding.subscriptionsContainer.alpha = 1f
            binding.subscriptionsContainer.isVisible = true
        }
        subsFragment.refreshIfNeeded()
    }

    private fun showOfflineOverlay() {
        hideBrowseLoadingOverlay(animate = false)
        if (isLibraryVisible || isSubscriptionsVisible) return
        binding.swipeRefreshLayout.isVisible = false
        binding.offlineOverlay.root.isVisible = true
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
        syncBottomBarVisibility()
        syncRootContainerBackground()
        binding.pageProgressBar.isVisible = false
        binding.incognitoBanner.isVisible = false
        binding.swipeRefreshLayout.isEnabled = false
        if (isWatchExpanded()) {
            watchMiniPlayerController.updateExpandedBoundsForOrientation()
        }

        val controller = WindowCompat.getInsetsController(window, binding.fullscreenContainer)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        updateKeepScreenOnFlag()
        ViewCompat.requestApplyInsets(binding.rootContainer)
        syncZoomControllerAvailability(showHudImmediately = true)
        scheduleFillScaleRefresh(180L)
    }

    private fun exitFullscreenMode() {
        if (!isFullscreen) return
        binding.fullscreenContainer.cancelActiveGesture()
        if (::landscapeLockController.isInitialized && landscapeLockController.isLocked) {
            landscapeLockController.setLocked(false)
        }
        customView?.let { v ->
            v.animate().cancel()
            v.scaleX = 1f
            v.scaleY = 1f
            v.translationX = 0f
            v.translationY = 0f
            if (v is ViewGroup && v.childCount == 1) {
                v.getChildAt(0)?.let { child ->
                    child.animate().cancel()
                    child.scaleX = 1f
                    child.scaleY = 1f
                    child.translationX = 0f
                    child.translationY = 0f
                }
            }
        }
        isFullscreen = false
        isFullscreenFromWatch = false
        isWatchFullscreenForced = false
        isVideoSettingsOpen = false
        suppressLandscapeWatchUntilMs = System.currentTimeMillis() + 700L
        binding.fullscreenContainer.isVisible = false
        binding.fullscreenContainer.removeAllViews()
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        updateLandscapeWatchState()

        if (!isLandscapeWatch) {
            syncBottomBarVisibility()
            syncRootContainerBackground()
            binding.incognitoBanner.isVisible =
                repository.appSettings.value.incognitoModeEnabled && !isInPipModeSafe() && !isWatchExpanded()
            binding.swipeRefreshLayout.isEnabled =
                repository.appSettings.value.swipeRefreshEnabled && !isLibraryVisible && !isSubscriptionsVisible && !isWatchExpanded()
            val controller = WindowCompat.getInsetsController(window, binding.rootContainer)
            controller.show(WindowInsetsCompat.Type.systemBars())
            applySystemBarAppearance()
        }
        updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
        if (isWatchActive()) {
            watchMiniPlayerController.updateExpandedBoundsForOrientation()
        }

        updateKeepScreenOnFlag()
        ViewCompat.requestApplyInsets(binding.rootContainer)
        syncZoomControllerAvailability(showHudImmediately = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
        if (newConfig.orientation != Configuration.ORIENTATION_LANDSCAPE && !isWatchFullscreenForced) {
            suppressLandscapeWatchUntilMs = 0L
        }
        updateLandscapeWatchState(newConfig.orientation, forceWebResize = true)
        ViewCompat.requestApplyInsets(binding.rootContainer)
        if (isFullscreen || isLandscapeWatch) {
            scheduleFillScaleRefresh(180L)
        }
    }

    private fun updateLandscapeWatchState(
        orientation: Int = resources.configuration.orientation,
        forceWebResize: Boolean = false
    ) {
        if (!::binding.isInitialized) return
        val watchExpanded = isWatchExpanded()
        if (!watchExpanded && isWatchFullscreenForced) {
            isWatchFullscreenForced = false
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        val suppressed = System.currentTimeMillis() < suppressLandscapeWatchUntilMs
        val next = !isFullscreen &&
            !suppressed &&
            !isInPipModeSafe() &&
            watchExpanded &&
            (isWatchFullscreenForced || orientation == Configuration.ORIENTATION_LANDSCAPE)

        if (next != isLandscapeWatch) {
            isLandscapeWatch = next
            val controller = WindowCompat.getInsetsController(window, binding.rootContainer)
            syncBottomBarVisibility()
            syncRootContainerBackground()
            if (next) {
                binding.topHeaderBar.visibility = View.INVISIBLE
                binding.incognitoBanner.isVisible = false
                binding.swipeRefreshLayout.isEnabled = false
                controller.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsetsCompat.Type.systemBars())
            } else if (!isFullscreen && !isInPipModeSafe()) {
                binding.incognitoBanner.isVisible =
                    repository.appSettings.value.incognitoModeEnabled && !isWatchExpanded()
                binding.swipeRefreshLayout.isEnabled =
                    repository.appSettings.value.swipeRefreshEnabled && !isLibraryVisible && !isSubscriptionsVisible && !isWatchExpanded()
                updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
                controller.show(WindowInsetsCompat.Type.systemBars())
                applySystemBarAppearance()
            }
            if (!next && !isFullscreen) {
                isVideoSettingsOpen = false
            }
            if (isWatchActive()) {
                watchMiniPlayerController.updateExpandedBoundsForOrientation(forceWebResize = forceWebResize)
            }
            updateKeepScreenOnFlag()
            ViewCompat.requestApplyInsets(binding.rootContainer)
        } else if (isWatchActive()) {
            syncBottomBarVisibility()
            syncRootContainerBackground()
            watchMiniPlayerController.updateExpandedBoundsForOrientation(forceWebResize = forceWebResize)
        }
        syncZoomControllerAvailability(showHudImmediately = next && !isFullscreen)
    }

    private fun onLandscapeLockChanged(locked: Boolean) {
        if (!locked) {
            lastWebControlsVisible = true
        }
        if (locked) {
            if (::landscapeGestureController.isInitialized) {
                landscapeGestureController.hideImmediate()
            }
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        } else {
            requestedOrientation = when {
                isFullscreen || isWatchFullscreenForced -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
        if (isWatchActive()) {
            watchMiniPlayerController.setScreenLocked(locked)
        } else {
            safeEvalJs(adBlockEngine.buildSetScreenLockedScript(locked))
        }
        syncZoomControllerAvailability(showHudImmediately = false)
    }

    private fun applyPlayerControlsVisibility(visible: Boolean) {
        hasControlsSyncFromWeb = true
        lastWebControlsVisible = visible
        if (!::landscapeLockController.isInitialized) return
        val inLandscapeMode = (isFullscreen || isLandscapeWatch) && !isInPipModeSafe()
        if (!inLandscapeMode || landscapeLockController.isLocked || isVideoSettingsOpen) return
        landscapeLockController.syncWithPlayerControls(visible)
    }

    private fun applyVideoSettingsMenuOpen(isOpen: Boolean) {
        if (isVideoSettingsOpen == isOpen) return
        isVideoSettingsOpen = isOpen
        if (isOpen) {
            if (::landscapeGestureController.isInitialized) {
                landscapeGestureController.hideImmediate()
            }
            binding.fullscreenContainer.cancelActiveGesture()
            if (::watchMiniPlayerController.isInitialized) {
                watchMiniPlayerController.zoomContainer.cancelActiveGesture()
            }
        }
        syncZoomControllerAvailability(showHudImmediately = false)
    }

    private fun syncZoomControllerAvailability(showHudImmediately: Boolean = false) {
        if (!::landscapeZoomController.isInitialized) return
        val inPip = isInPipModeSafe()
        val inLandscapeMode = (isFullscreen || isLandscapeWatch) && !inPip
        val locked = ::landscapeLockController.isInitialized && landscapeLockController.isLocked
        val suppressedByMenu = isVideoSettingsOpen
        val enteredLandscapeMode = !wasLandscapeLockAvailable && inLandscapeMode
        wasLandscapeLockAvailable = inLandscapeMode

        if (enteredLandscapeMode) {
            hasControlsSyncFromWeb = false
            lastWebControlsVisible = true
        } else if (!inLandscapeMode) {
            hasControlsSyncFromWeb = false
            lastWebControlsVisible = true
            pendingFillScaleRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingFillScaleRefreshRunnable = null
        }

        if (::landscapeLockController.isInitialized) {
            landscapeLockController.setAvailability(inLandscapeMode)
            if (suppressedByMenu && !locked) {
                landscapeLockController.hideButtonImmediately()
            } else if (inLandscapeMode && !locked) {
                if (hasControlsSyncFromWeb) {
                    landscapeLockController.syncWithPlayerControls(lastWebControlsVisible)
                } else if (enteredLandscapeMode || showHudImmediately) {
                    landscapeLockController.syncWithPlayerControls(true)
                }
            }
        }

        val gesturesAllowed = !suppressedByMenu && !locked
        val allowFullscreenZoom = isFullscreen && !inPip && gesturesAllowed
        val allowWatchZoom = isLandscapeWatch && !isFullscreen && !inPip && isWatchExpanded() && gesturesAllowed
        val allowPortraitMinimize = isWatchExpanded() && !isLandscapeWatch && !isFullscreen && !inPip && !suppressedByMenu
        val allowSeek = gesturesAllowed && (allowFullscreenZoom || allowWatchZoom || allowPortraitMinimize)
        binding.fullscreenContainer.zoomEnabled = allowFullscreenZoom
        binding.fullscreenContainer.landscapeGesturesEnabled = allowFullscreenZoom
        binding.fullscreenContainer.seekGestureEnabled = allowFullscreenZoom
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.zoomContainer.zoomEnabled = allowWatchZoom
            watchMiniPlayerController.zoomContainer.landscapeGesturesEnabled = allowWatchZoom
            watchMiniPlayerController.zoomContainer.portraitMinimizeEnabled = allowPortraitMinimize
            watchMiniPlayerController.zoomContainer.seekGestureEnabled = allowSeek && !allowFullscreenZoom
        }

        if (inLandscapeMode && (isFullscreen || isWatchExpanded())) {
            landscapeZoomController.setHudSuppressed(suppressedByMenu || locked)
            landscapeZoomController.activate(showHudImmediately = showHudImmediately && gesturesAllowed)
        } else {
            landscapeZoomController.deactivate(resetZoom = true)
            if (::landscapeGestureController.isInitialized) {
                landscapeGestureController.resetBrightnessOverrideOnPortrait()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        val watchActive = isWatchActive()
        val keepAliveForPip = isInPipModeSafe() || enteringPipMode || shouldAutoEnterSystemPip()
        if (watchActive) {
            if (isWebViewAlive) {
                binding.webView.onPause()
            }
            watchMiniPlayerController.onPause(keepAliveForPip)
        } else {
            if (keepAliveForPip && isWebViewAlive) {
                binding.webView.setKeepPlayingInBackground(true)
                binding.webView.onResume()
                safeEvalJs(adBlockEngine.buildSetPipModeScript(true))
            } else if (isWebViewAlive) {
                binding.webView.onPause()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (pendingPipExitDecision && !isInPipModeSafe()) {
            pendingPipExitDecision = false
            completeRestoreFromPip()
        }
    }

    override fun onResume() {
        super.onResume()
        enteringPipMode = false
        if (pendingPipExitDecision && !isInPipModeSafe()) {
            pendingPipExitDecision = false
            completeRestoreFromPip()
        }
        if (isWebViewAlive) {
            binding.webView.onResume()
        }
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.onResume()
        }
        updateKeepScreenOnFlag()
        updateSystemPipParams()
    }

    override fun onStop() {
        super.onStop()
        val inPip = isInPipModeSafe() || enteringPipMode
        if (!inPip && pendingPipExitDecision) {
            pendingPipExitDecision = false
            if (isWatchActive()) {
                watchMiniPlayerController.close(animate = false)
            } else {
                if (isFullscreen) {
                    exitFullscreenMode()
                }
                if (isWebViewAlive) {
                    binding.webView.setKeepPlayingInBackground(false)
                    safeEvalJs(adBlockEngine.buildStopWatchPlaybackScript())
                }
                isVideoPlaying = false
            }
        }
        if (!inPip && isWebViewAlive) {
            binding.webView.onPause()
        }
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.onStop(inPip)
        }
        runCatching { CookieManager.getInstance().flush() }
    }

    private fun shouldAutoEnterSystemPip(): Boolean {
        val watchWantsPip = isWatchActive() && watchMiniPlayerController.shouldKeepPlayingInPip
        return repository.appSettings.value.autoPipEnabled && (
            watchWantsPip ||
                isFullscreen ||
                (isVideoPlaying && !isLibraryVisible && !isSubscriptionsVisible)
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
        val watchActive = isWatchActive()
        val activePlaying = if (watchActive) watchMiniPlayerController.isPlaying else isVideoPlaying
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
            val watchActive = isWatchActive()
            val activePlaying = if (watchActive) watchMiniPlayerController.isPlaying else isVideoPlaying
            val autoEnter = shouldAutoEnterSystemPip()
            val sig = "$autoEnter|$activePlaying|$watchActive|${isInPipModeSafe()}"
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
            if (isWatchActive()) {
                watchMiniPlayerController.notifyEnteringPip()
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

        val watchActive = isWatchActive()
        val hideChrome = isInPictureInPictureMode || isFullscreen || isLandscapeWatch
        syncBottomBarVisibility()
        syncRootContainerBackground()
        binding.incognitoBanner.isVisible =
            !hideChrome && !isWatchExpanded() && repository.appSettings.value.incognitoModeEnabled
        binding.pageProgressBar.isVisible = false

        if (isInPictureInPictureMode) {
            pendingPipExitDecision = false
            isVideoSettingsOpen = false
            if (::landscapeLockController.isInitialized && landscapeLockController.isLocked) {
                landscapeLockController.setLocked(false)
            }
            closeSearchOverlay(animate = false)
            binding.topHeaderBar.isVisible = false
            binding.libraryContainer.isVisible = false
            binding.subscriptionsContainer.isVisible = false
            binding.offlineOverlay.root.isVisible = false
            syncZoomControllerAvailability(showHudImmediately = false)
            if (watchActive) {
                binding.swipeRefreshLayout.isVisible = false
                watchMiniPlayerController.setSystemPipMode(true)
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
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                pendingPipExitDecision = false
                completeRestoreFromPip()
            } else {
                // While in PiP, the Activity stays STARTED (paused). On PiP dismiss (X),
                // Android calls onStop() next; on PiP expand/restore, Android calls onResume().
                // Defer restoration until onResume() vs onStop() so closing PiP cancels cleanly.
                pendingPipExitDecision = true
                if (watchActive) {
                    watchMiniPlayerController.onPause(keepAliveForPip = false)
                } else if (isWebViewAlive) {
                    binding.webView.setKeepPlayingInBackground(false)
                }
            }
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun completeRestoreFromPip() {
        val watchActive = isWatchActive()
        if (watchActive) {
            watchMiniPlayerController.setSystemPipMode(false)
        } else {
            if (isWebViewAlive) binding.webView.setKeepPlayingInBackground(false)
            safeEvalJs(adBlockEngine.buildSetPipModeScript(false))
        }
        binding.libraryContainer.isVisible = isLibraryVisible
        binding.subscriptionsContainer.isVisible = isSubscriptionsVisible
        val showingOverlay = isLibraryVisible || isSubscriptionsVisible
        binding.swipeRefreshLayout.isVisible = !hasMainFrameError
        binding.swipeRefreshLayout.alpha = 1f
        binding.offlineOverlay.root.isVisible = !showingOverlay && hasMainFrameError
        syncBottomBarVisibility()
        syncRootContainerBackground()
        val hideChrome = isFullscreen || isLandscapeWatch || isInPipModeSafe()
        binding.incognitoBanner.isVisible =
            !hideChrome && !isWatchExpanded() && repository.appSettings.value.incognitoModeEnabled
        updateLandscapeWatchState()
        updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
        updateSystemPipParams()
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

    private fun protectActivePlaybackForDownload() {
        if (isWatchActive()) {
            watchMiniPlayerController.protectPlaybackForAction(11000L)
        } else if (isWebViewAlive && isVideoPlaying) {
            safeEvalJs(adBlockEngine.buildProtectWatchPlaybackScript(11000L))
        }
    }

    private fun showDownloadQualitySheet(url: String, title: String, channelName: String) {
        if (!YoutubeUrlHelper.isWatchableVideoUrl(url)) {
            showSnackbar(getString(R.string.msg_no_active_video))
            return
        }
        protectActivePlaybackForDownload()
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

    // --- WebBridge.BridgeListener (Browse WebView) ---

    override fun onPlaybackStateChanged(isPlaying: Boolean) {
        if (isVideoPlaying != isPlaying) {
            isVideoPlaying = isPlaying
            updateKeepScreenOnFlag()
            updateSystemPipParams()
        }
        if (isPlaying && !isWatchActive() && isFullscreen && ::landscapeZoomController.isInitialized && landscapeZoomController.isActive) {
            landscapeZoomController.refreshFillScale()
        }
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
        if (route == AppRoute.WATCH && YoutubeUrlHelper.isWatchableVideoUrl(url)) {
            val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
            watchMiniPlayerController.openVideo(normalized, startExpanded = true)
            if (isWebViewAlive && binding.webView.canGoBack()) {
                binding.webView.goBack()
            } else {
                loadUrlInWebView(YoutubeUrlHelper.HOME_URL)
            }
            return
        }
        lastAutoResumedVideoId = null
        syncUiForUrl(url)
    }

    override fun onOpenVideoRequested(url: String) {
        if (!YoutubeUrlHelper.isWatchableVideoUrl(url)) return
        watchMiniPlayerController.openVideo(
            YoutubeUrlHelper.normalizeToMobileUrl(url),
            startExpanded = true
        )
    }

    override fun onPlaybackProgress(url: String, positionSec: Int, durationSec: Int) {
        saveThrottledPlaybackProgress(url, positionSec, durationSec)
    }

    private fun saveThrottledPlaybackProgress(url: String, positionSec: Int, durationSec: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        val key = YoutubeUrlHelper.extractVideoId(url) ?: url
        val nearEnd = durationSec > 10 && positionSec >= durationSec - 6
        if (!nearEnd && key == lastDbProgressVideoKey && (now - lastDbProgressSaveAtMs) < 10_000L) {
            return
        }
        lastDbProgressVideoKey = key
        lastDbProgressSaveAtMs = now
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

    override fun onVideoMenuOpenChanged(isOpen: Boolean) {
        if (!isWatchActive() && !isFullscreenFromWatch) {
            applyVideoSettingsMenuOpen(isOpen)
        }
    }

    override fun onPlayerControlsVisibilityChanged(visible: Boolean) {
        if (!isWatchActive() && !isFullscreenFromWatch) {
            applyPlayerControlsVisibility(visible)
        }
    }

    override fun onScrubberTouchActiveChanged(active: Boolean) {
        binding.fullscreenContainer.setChildScrubberTouchActive(active)
        if (isWatchActive()) {
            watchMiniPlayerController.onScrubberTouchActiveChanged(active)
        }
    }

    override fun onAdSkipped() {
        adBlockEngine.recordSkippedAd()
    }

    override fun onShareRequested(url: String, title: String) {
        shareLink(url, title)
    }

    override fun onDownloadRequested(url: String, title: String, channelName: String) {
        val targetUrl = url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) }
            ?: watchMiniPlayerController.activeVideoUrl.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) }
            ?: currentVideoUrl
        val resolvedTitle = title.ifBlank { watchMiniPlayerController.activeVideoTitle.ifBlank { currentVideoTitle } }
        val resolvedChannel = channelName.ifBlank { watchMiniPlayerController.activeVideoChannel.ifBlank { currentVideoChannel } }
        showDownloadQualitySheet(targetUrl, resolvedTitle, resolvedChannel)
    }

    override fun onSaveRequested(url: String, title: String, channelName: String) {
        val targetUrl = url.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) }
            ?: watchMiniPlayerController.activeVideoUrl.takeIf { YoutubeUrlHelper.isWatchableVideoUrl(it) }
            ?: currentVideoUrl
        val resolvedTitle = title.ifBlank { watchMiniPlayerController.activeVideoTitle.ifBlank { currentVideoTitle } }
        val resolvedChannel = channelName.ifBlank { watchMiniPlayerController.activeVideoChannel.ifBlank { currentVideoChannel } }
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
            val cleanInput = channelName.takeUnless { it.equals("YouTube Channel", ignoreCase = true) }.orEmpty()
            val handleFallback = runCatching {
                Uri.parse(channelUrl).pathSegments.firstOrNull { it.startsWith("@") }
            }.getOrNull().orEmpty()
            val resolvedName = cleanInput
                .ifBlank { watchMiniPlayerController.activeVideoChannel.takeIf { isWatchActive() }.orEmpty() }
                .ifBlank { currentVideoChannel }
                .ifBlank { handleFallback }
                .ifBlank { "YouTube Channel" }
            val subscribed = repository.toggleSubscription(resolvedName, channelUrl, avatarUrl)
            val msg = getString(
                if (subscribed) R.string.msg_subscribed_channel else R.string.msg_unsubscribed_channel,
                resolvedName
            )
            val snackbar = Snackbar.make(binding.rootContainer, msg, Snackbar.LENGTH_LONG)
            if (binding.bottomNavigation.isVisible && !isWatchExpanded()) {
                snackbar.setAnchorView(binding.bottomNavigation)
            }
            if (subscribed) {
                snackbar.setAction(R.string.action_view) { openSubscriptionsScreen() }
            }
            snackbar.show()
        }
    }

    override fun onNotInterestedRequested(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ) {
        val snapshot = repository.markNotInterested(url, title, channelName, channelUrl)
        syncNotInterestedProfileToWebView()
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.syncNotInterestedProfile()
        }
        val snackbar = Snackbar.make(
            binding.rootContainer,
            getString(R.string.msg_not_interested_removed),
            Snackbar.LENGTH_LONG
        )
        if (binding.bottomNavigation.isVisible && !isWatchExpanded()) {
            snackbar.setAnchorView(binding.bottomNavigation)
        }
        if (snapshot != null) {
            snackbar.setAction(R.string.action_undo) {
                repository.restoreNotInterestedSnapshot(snapshot)
                val restored = repository.notInterestedProfileFlow.value
                safeEvalJs(adBlockEngine.buildRestoreNotInterestedCardScript(snapshot.videoId, restored))
                if (::watchMiniPlayerController.isInitialized) {
                    watchMiniPlayerController.restoreNotInterestedCard(snapshot.videoId)
                }
            }
        }
        snackbar.show()
    }

    override fun onOpenCardMenuRequested(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ) {
        showCardActionSheet(url, title, channelName, channelUrl)
    }

    private fun showCardActionSheet(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ) {
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        if (!YoutubeUrlHelper.isWatchableVideoUrl(normalized)) {
            showSnackbar(getString(R.string.msg_no_active_video))
            return
        }
        val existing = supportFragmentManager.findFragmentByTag(CardActionBottomSheet.TAG)
        if (existing == null && !isFinishing && !isDestroyed) {
            CardActionBottomSheet.newInstance(
                url = normalized,
                title = title,
                channelName = channelName,
                channelUrl = channelUrl
            ).show(supportFragmentManager, CardActionBottomSheet.TAG)
        }
    }

    // --- CardActionBottomSheet.Host ---

    override fun onCardDownloadRequested(url: String, title: String, channelName: String) {
        showDownloadQualitySheet(url, title, channelName)
    }

    override fun onCardPlayRequested(url: String) {
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        val route = YoutubeUrlHelper.detectRoute(normalized)
        if (route == AppRoute.SHORTS) {
            if (isWatchActive()) {
                watchMiniPlayerController.close(animate = false)
            }
            showWebViewContent(animate = false)
            syncBottomNavWithUrl(normalized)
            navigateUrlSmoothly(normalized)
        } else {
            onOpenVideoRequested(normalized)
        }
    }

    override fun onCardWatchLaterRequested(url: String, title: String, channelName: String) {
        onSaveRequested(url, title, channelName)
    }

    override fun onCardShareRequested(url: String, title: String) {
        shareLink(url, title)
    }

    override fun onCardNotInterestedRequested(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ) {
        onNotInterestedRequested(url, title, channelName, channelUrl)
    }

    // --- WatchMiniPlayerController.Host ---

    override fun onWatchStateChanged(state: WatchPlayerState, videoUrl: String, isPlaying: Boolean) {
        if (state == WatchPlayerState.HIDDEN && isFullscreen && isFullscreenFromWatch) {
            exitFullscreenMode()
        }
        safeEvalJs(adBlockEngine.buildSetMiniPlayerActiveScript(state != WatchPlayerState.HIDDEN))
        if (isWebViewAlive) {
            if (state == WatchPlayerState.EXPANDED) {
                binding.webView.onPause()
            } else if (!isLibraryVisible && !isSubscriptionsVisible && !isFullscreen) {
                binding.webView.onResume()
            }
        }
        updateLandscapeWatchState()
        updateTopHeaderForUrl(if (isWebViewAlive) binding.webView.url ?: currentVideoUrl else currentVideoUrl)
        applyAppSettingsToUi(repository.appSettings.value)
        updateKeepScreenOnFlag()
        updateSystemPipParams()
        if (isPlaying && (isLandscapeWatch || isFullscreen) && ::landscapeZoomController.isInitialized && landscapeZoomController.isActive) {
            landscapeZoomController.refreshFillScale()
        }
    }

    override fun onWatchOpenBrowseUrl(url: String) {
        val route = YoutubeUrlHelper.detectRoute(url)
        if (route == AppRoute.SHORTS) {
            watchMiniPlayerController.close(animate = false)
        }
        showWebViewContent(animate = false)
        syncBottomNavWithUrl(url)
        navigateUrlSmoothly(url)
    }

    override fun onWatchShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (customView != null) {
            callback.onCustomViewHidden()
            return
        }
        customView = view
        customViewCallback = callback
        isFullscreenFromWatch = true
        enterFullscreenMode(view)
    }

    override fun onWatchHideCustomView() {
        exitFullscreenMode()
    }

    override fun onWatchShareRequested(url: String, title: String) {
        shareLink(url, title)
    }

    override fun onWatchDownloadRequested(url: String, title: String, channelName: String) {
        onDownloadRequested(url, title, channelName)
    }

    override fun onWatchSaveRequested(url: String, title: String, channelName: String) {
        onSaveRequested(url, title, channelName)
    }

    override fun onWatchSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) {
        onSubscribeRequested(channelName, channelUrl, avatarUrl)
    }

    override fun onWatchNotInterestedRequested(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ) {
        onNotInterestedRequested(url, title, channelName, channelUrl)
    }

    override fun onWatchOpenCardMenuRequested(
        url: String,
        title: String,
        channelName: String,
        channelUrl: String
    ) {
        showCardActionSheet(url, title, channelName, channelUrl)
    }

    override fun onWatchAdSkipped() {
        adBlockEngine.recordSkippedAd()
    }

    override fun onWatchVideoMetaUpdated(url: String, title: String, channelName: String) {
        if (YoutubeUrlHelper.isWatchableVideoUrl(url)) {
            recordCurrentVideoIfNeeded(url, title, channelName)
        }
    }

    override fun onWatchPlaybackProgress(url: String, positionSec: Int, durationSec: Int) {
        saveThrottledPlaybackProgress(url, positionSec, durationSec)
    }

    override fun onWatchRendererRecovered() {
        if (!isFinishing && !isDestroyed) {
            showSnackbar(getString(R.string.msg_renderer_recovered))
        }
    }

    override fun onWatchProgressBarChanged(progress: Int) = Unit

    override fun onWatchVideoMenuOpenChanged(isOpen: Boolean) {
        applyVideoSettingsMenuOpen(isOpen)
    }

    override fun onWatchPlayerControlsVisibilityChanged(visible: Boolean) {
        applyPlayerControlsVisibility(visible)
    }

    override fun onWatchSimulatedFullscreenChanged(isFullscreen: Boolean) {
        if (!isWatchActive()) return
        if (isFullscreen) {
            if (watchMiniPlayerController.isMini) {
                watchMiniPlayerController.expand(animate = false)
            }
            isWatchFullscreenForced = true
            suppressLandscapeWatchUntilMs = 0L
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            updateLandscapeWatchState(Configuration.ORIENTATION_LANDSCAPE)
            scheduleFillScaleRefresh(180L)
        } else {
            isWatchFullscreenForced = false
            suppressLandscapeWatchUntilMs = System.currentTimeMillis() + 700L
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            updateLandscapeWatchState()
        }
    }

    override fun isFullscreenActive(): Boolean = isFullscreen

    override fun isLandscapeWatchActive(): Boolean = isLandscapeWatch

    private fun openLibraryTab(tab: LibraryTab) {
        if (isWatchExpanded()) {
            watchMiniPlayerController.minimize(animate = true)
        }
        selectBottomNavProgrammatically(R.id.nav_library)
        showLibraryContent(animate = true)
        (supportFragmentManager.findFragmentByTag(LibraryFragment.TAG) as? LibraryFragment)
            ?.selectTab(tab)
        if (tab == LibraryTab.DOWNLOADS && !isVideoPlaying && (!isWatchActive() || !watchMiniPlayerController.isPlaying)) {
            maybeRequestNotificationPermission()
        }
    }

    private fun openSubscriptionsScreen() {
        if (isWatchExpanded()) {
            watchMiniPlayerController.minimize(animate = true)
        }
        selectBottomNavProgrammatically(R.id.nav_subscriptions)
        showSubscriptionsContent(animate = true)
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
        if (openInYoutube) {
            openInOfficialYoutubeApp(url)
            return
        }
        protectActivePlaybackForDownload()
        (application as TubeLiteApp).downloadManager.enqueueDownload(
            url = url,
            title = title,
            channelName = channelName,
            quality = quality
        )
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

    private fun maybeRequestNotificationPermission() {
        if (hasPromptedNotificationPermission || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return
        }
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            hasPromptedNotificationPermission = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // --- LibraryFragment.Host ---

    override fun onOpenVideoFromLibrary(url: String) {
        val normalized = YoutubeUrlHelper.normalizeToMobileUrl(url)
        val videoId = YoutubeUrlHelper.extractVideoId(normalized)
        if (videoId != null) {
            watchMiniPlayerController.openVideo(
                YoutubeUrlHelper.buildWatchUrl(videoId),
                startExpanded = true
            )
            return
        }
        if (isWatchExpanded()) {
            watchMiniPlayerController.minimize(animate = true)
        }
        lastAutoResumedVideoId = null
        pendingExplicitResumeSec = 0
        showWebViewContent(animate = false)
        selectBottomNavProgrammatically(R.id.nav_home)
        navigateUrlSmoothly(normalized)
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
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.syncSettings()
            watchMiniPlayerController.reloadCurrentIfActive()
        }
        if (isWebViewAlive) {
            binding.webView.reload()
        }
        showSnackbar(getString(R.string.msg_reload_to_apply))
    }

    override fun onSettingsUpdated(settings: AppSettings) {
        applyAppSettingsToUi(settings)
        syncSettingsToWebView()
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.syncSettings()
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
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.clearCache()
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
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.syncSettings()
        }
        showSnackbar(getString(R.string.msg_settings_reset))
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(commitHideBrowseOverlayRunnable)
        mainHandler.removeCallbacks(safetyHideBrowseOverlayRunnable)
        pendingFillScaleRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingFillScaleRefreshRunnable = null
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
        if (::landscapeLockController.isInitialized) {
            landscapeLockController.release()
        }
        if (::watchMiniPlayerController.isInitialized) {
            watchMiniPlayerController.destroy()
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
