package com.example.download

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.adblock.AdBlockEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext

/**
 * Last-resort in-app Chromium fallback when YouTube enforces PO-Tokens / BotGuard checks or HTTP 403
 * on native InnerTube APIs. Uses an isolated offscreen WebView with MediaSource disabled so YouTube's
 * own player.js solves signatureCipher, n-param, and PO-Token into a direct progressive MP4 stream,
 * then streams via OkHttp or directly through Chromium's in-page fetch() bridge.
 */
class WebViewDownloadFallback(
    private val appContext: Context,
    private val adBlockEngine: AdBlockEngine = AdBlockEngine(isEnabled = true)
) {

    data class WebViewMeta(
        val title: String,
        val channelName: String,
        val durationSec: Int
    )

    private data class CapturedMediaUrl(
        val cleanUrl: String,
        val rawUrl: String,
        val contentLength: Long,
        val userAgent: String,
        val headers: Map<String, String>,
        val meta: WebViewMeta
    )

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun extractAndDownload(
        videoId: String,
        partFile: File,
        targetFile: File,
        onMetaDiscovered: suspend (WebViewMeta) -> Unit,
        tryOkHttpDownload: suspend (
            url: String,
            userAgent: String,
            headers: Map<String, String>,
            knownTotalBytes: Long
        ) -> Long,
        onProgress: suspend (downloaded: Long, totalBytes: Long) -> Unit
    ): Pair<File, Long> {
        val aborted = AtomicBoolean(false)
        val downloadToken = UUID.randomUUID().toString()
        val capturedDeferred = CompletableDeferred<CapturedMediaUrl>()
        val fetchDoneDeferred = CompletableDeferred<Result<Long>>()
        val bytesWritten = AtomicLong(0L)
        val totalBytesRef = AtomicLong(0L)
        val lastProgressEmitMs = AtomicLong(0L)

        var webView: WebView? = null
        var webUa = WebSettings.getDefaultUserAgent(appContext)
        val mainHandler = Handler(Looper.getMainLooper())
        var pollRunnable: Runnable? = null

        val bridgeOutputLock = Any()
        var bufferedOut: BufferedOutputStream? = null

        val bridge = object {
            @JavascriptInterface
            fun onCapturedUrl(rawUrl: String?, title: String?, author: String?, durationSec: Int) {
                if (rawUrl.isNullOrBlank()) return
                val parsed = YoutubeStreamExtractor.parseCapturedWebViewUrl(
                    videoId = videoId,
                    rawUrl = rawUrl,
                    userAgent = webUa,
                    originHeader = "https://m.youtube.com"
                ) ?: return
                if (!parsed.isVideo) return

                if (!title.isNullOrBlank() || !author.isNullOrBlank() || durationSec > 0) {
                    YoutubeStreamExtractor.recordWebViewVideoMeta(
                        videoId = videoId,
                        title = title.orEmpty().trim(),
                        channelName = author.orEmpty().trim(),
                        durationSec = durationSec.coerceAtLeast(0)
                    )
                }

                if (!capturedDeferred.isCompleted) {
                    capturedDeferred.complete(
                        CapturedMediaUrl(
                            cleanUrl = parsed.cleanUrl,
                            rawUrl = rawUrl,
                            contentLength = parsed.contentLength,
                            userAgent = webUa,
                            headers = buildWebViewHeaders(),
                            meta = WebViewMeta(
                                title = title.orEmpty().trim(),
                                channelName = author.orEmpty().trim(),
                                durationSec = durationSec.coerceAtLeast(0)
                            )
                        )
                    )
                }
            }

            @JavascriptInterface
            fun onMetaUpdate(title: String?, author: String?, durationSec: Int) {
                YoutubeStreamExtractor.recordWebViewVideoMeta(
                    videoId = videoId,
                    title = title.orEmpty().trim(),
                    channelName = author.orEmpty().trim(),
                    durationSec = durationSec.coerceAtLeast(0)
                )
            }

            @JavascriptInterface
            fun isAborted(token: String?): Boolean {
                return token != downloadToken || aborted.get()
            }

            @JavascriptInterface
            fun onStreamStart(token: String?, totalBytes: Long) {
                if (token != downloadToken || aborted.get()) return
                if (totalBytes > 0L) {
                    totalBytesRef.compareAndSet(0L, totalBytes)
                }
                synchronized(bridgeOutputLock) {
                    partFile.parentFile?.mkdirs()
                    if (partFile.exists()) partFile.delete()
                    bufferedOut = BufferedOutputStream(FileOutputStream(partFile, false), 64 * 1024)
                    bytesWritten.set(0L)
                }
            }

            @JavascriptInterface
            fun onStreamChunk(token: String?, base64Data: String?, totalBytes: Long) {
                if (token != downloadToken || aborted.get() || base64Data.isNullOrEmpty()) return
                val decoded = Base64.decode(base64Data, Base64.DEFAULT)
                val writtenNow: Long
                synchronized(bridgeOutputLock) {
                    val out = bufferedOut ?: run {
                        partFile.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(partFile, false), 64 * 1024).also {
                            bufferedOut = it
                        }
                    }
                    out.write(decoded)
                    writtenNow = bytesWritten.addAndGet(decoded.size.toLong())
                }
                if (totalBytes > 0L) {
                    totalBytesRef.set(totalBytes)
                }
                val now = System.currentTimeMillis()
                val prev = lastProgressEmitMs.get()
                if (now - prev >= 260L && lastProgressEmitMs.compareAndSet(prev, now)) {
                    runCatching {
                        kotlinx.coroutines.runBlocking {
                            onProgress(writtenNow, totalBytesRef.get())
                        }
                    }
                }
            }

            @JavascriptInterface
            fun onStreamComplete(token: String?, finalLoaded: Long) {
                if (token != downloadToken) return
                val finalSize: Long
                synchronized(bridgeOutputLock) {
                    runCatching { bufferedOut?.flush() }
                    runCatching { bufferedOut?.close() }
                    bufferedOut = null
                    finalSize = if (partFile.exists()) partFile.length() else finalLoaded
                }
                if (finalSize > 1024L) {
                    fetchDoneDeferred.complete(Result.success(finalSize))
                } else {
                    fetchDoneDeferred.complete(Result.failure(IOException("WebView downloaded empty file")))
                }
            }

            @JavascriptInterface
            fun onStreamError(token: String?, message: String?) {
                if (token != downloadToken) return
                synchronized(bridgeOutputLock) {
                    runCatching { bufferedOut?.close() }
                    bufferedOut = null
                }
                fetchDoneDeferred.complete(
                    Result.failure(IOException(message?.takeIf { it.isNotBlank() } ?: "WebView stream fetch failed"))
                )
            }
        }

        val currentJob = coroutineContext[Job]
        val cancelRegistration = currentJob?.invokeOnCompletion {
            aborted.set(true)
            capturedDeferred.cancel()
            fetchDoneDeferred.cancel()
        }

        try {
            withContext(Dispatchers.Main) {
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)

                val wv = WebView(appContext)
                webView = wv
                cm.setAcceptThirdPartyCookies(wv, true)
                wv.settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    mediaPlaybackRequiresUserGesture = false
                    allowFileAccess = false
                    allowContentAccess = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    webUa = userAgentString
                }
                wv.layout(0, 0, 320, 180)
                wv.addJavascriptInterface(bridge, JS_BRIDGE_NAME)

                if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    runCatching {
                        WebViewCompat.addDocumentStartJavaScript(
                            wv,
                            buildDisableMseAndHookScript(),
                            YOUTUBE_ORIGINS
                        )
                    }
                }

                wv.webChromeClient = object : WebChromeClient() {
                    override fun getDefaultVideoPoster(): Bitmap =
                        Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                }

                wv.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val url = request?.url?.toString() ?: return null
                        if (url.contains("googlevideo.com/videoplayback")) {
                            val parsed = YoutubeStreamExtractor.parseCapturedWebViewUrl(
                                videoId = videoId,
                                rawUrl = url,
                                userAgent = webUa,
                                originHeader = "https://m.youtube.com"
                            )
                            if (parsed != null && parsed.isVideo && !capturedDeferred.isCompleted) {
                                capturedDeferred.complete(
                                    CapturedMediaUrl(
                                        cleanUrl = parsed.cleanUrl,
                                        rawUrl = url,
                                        contentLength = parsed.contentLength,
                                        userAgent = webUa,
                                        headers = buildWebViewHeaders(),
                                        meta = WebViewMeta("", "", 0)
                                    )
                                )
                            }
                        }
                        if (adBlockEngine.shouldBlockRequest(url)) {
                            return adBlockEngine.createResponseForBlockedUrl(url)
                        }
                        return super.shouldInterceptRequest(view, request)
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                            view?.evaluateJavascript(buildDisableMseAndHookScript(), null)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        view?.evaluateJavascript(buildProbeVideoScript(), null)
                    }
                }

                pollRunnable = object : Runnable {
                    override fun run() {
                        if (aborted.get() || capturedDeferred.isCompleted) return
                        wv.evaluateJavascript(buildProbeVideoScript(), null)
                        mainHandler.postDelayed(this, 450L)
                    }
                }
                mainHandler.postDelayed(pollRunnable!!, 500L)
                wv.loadUrl("https://m.youtube.com/watch?v=$videoId&bpctr=9999999999&has_verified=1")
            }

            val captured = withTimeoutOrNull(20_000L) {
                capturedDeferred.await()
            } ?: throw IOException("Timed out extracting playable stream inside browser")

            if (captured.meta.title.isNotBlank() || captured.meta.channelName.isNotBlank() || captured.meta.durationSec > 0) {
                onMetaDiscovered(captured.meta)
            }

            // First try downloading the captured Chromium URL directly via fast OkHttp
            val okHttpBytes = runCatching {
                tryOkHttpDownload(
                    captured.cleanUrl,
                    captured.userAgent,
                    captured.headers,
                    captured.contentLength
                )
            }.getOrNull()

            if (okHttpBytes != null && okHttpBytes > 1024L && partFile.exists() && partFile.length() > 1024L) {
                moveFileToTarget(partFile, targetFile)
                return targetFile to okHttpBytes
            }

            // OkHttp rejected the URL (e.g. Chromium TLS / BotGuard / header binding): stream directly
            // inside the active Chromium WebView via JS fetch() -> bridge chunks.
            if (partFile.exists()) partFile.delete()
            totalBytesRef.set(captured.contentLength.coerceAtLeast(0L))

            val wvActive = webView ?: throw IOException("WebView unavailable for stream download")
            withContext(Dispatchers.Main) {
                wvActive.evaluateJavascript(
                    buildInPageFetchScript(
                        token = downloadToken,
                        streamUrl = captured.cleanUrl,
                        knownTotalBytes = captured.contentLength
                    ),
                    null
                )
            }

            // Wait cleanly while bridge streams chunks; enforce stall watchdog
            var lastBytesSeen = -1L
            var stagnantTicks = 0
            while (coroutineContext.isActive && !aborted.get() && !fetchDoneDeferred.isCompleted) {
                delay(500L)
                val cur = bytesWritten.get()
                if (cur == lastBytesSeen) {
                    stagnantTicks++
                    if (stagnantTicks >= 60) {
                        throw IOException("Browser stream download stalled")
                    }
                } else {
                    lastBytesSeen = cur
                    stagnantTicks = 0
                }
            }

            val result = fetchDoneDeferred.await()
            val finalBytes = result.getOrThrow()
            if (!partFile.exists() || partFile.length() <= 1024L) {
                throw IOException("Downloaded file is empty or incomplete")
            }
            onProgress(finalBytes, finalBytes.coerceAtLeast(totalBytesRef.get()))
            moveFileToTarget(partFile, targetFile)
            return targetFile to finalBytes
        } finally {
            cancelRegistration?.dispose()
            aborted.set(true)
            synchronized(bridgeOutputLock) {
                runCatching { bufferedOut?.close() }
                bufferedOut = null
            }
            withContext(NonCancellable + Dispatchers.Main) {
                pollRunnable?.let { mainHandler.removeCallbacks(it) }
                webView?.apply {
                    runCatching {
                        stopLoading()
                        loadUrl("about:blank")
                        removeJavascriptInterface(JS_BRIDGE_NAME)
                        destroy()
                    }
                }
                webView = null
            }
        }
    }


    private fun buildWebViewHeaders(): Map<String, String> {
        val headers = linkedMapOf(
            "Origin" to "https://m.youtube.com",
            "Referer" to "https://m.youtube.com/"
        )
        val cookie = runCatching {
            CookieManager.getInstance().getCookie("https://m.youtube.com")?.takeIf { it.isNotBlank() }
        }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            headers["Cookie"] = cookie
        }
        return headers
    }

    private fun moveFileToTarget(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    companion object {
        private const val JS_BRIDGE_NAME = "TubeLiteDownloadBridge"
        private val YOUTUBE_ORIGINS = setOf(
            "https://m.youtube.com",
            "https://www.youtube.com"
        )

        private fun buildDisableMseAndHookScript(): String = """
            (function() {
              try {
                if (window.MediaSource) {
                  window.MediaSource.isTypeSupported = function() { return false; };
                }
              } catch (e) {}
              try { delete window.MediaSource; } catch (e) { try { window.MediaSource = undefined; } catch(_) {} }
              try { delete window.ManagedMediaSource; } catch (e) { try { window.ManagedMediaSource = undefined; } catch(_) {} }
              try { delete window.WebKitMediaSource; } catch (e) { try { window.WebKitMediaSource = undefined; } catch(_) {} }
              try {
                if (!window.__tlSrcHooked && typeof HTMLMediaElement !== 'undefined') {
                  window.__tlSrcHooked = true;
                  var desc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
                  if (desc && desc.set) {
                    Object.defineProperty(HTMLMediaElement.prototype, 'src', {
                      configurable: true,
                      get: desc.get,
                      set: function(val) {
                        try {
                          this.muted = true;
                          this.volume = 0;
                          if (typeof val === 'string' && val.indexOf('googlevideo.com/videoplayback') >= 0 && window.$JS_BRIDGE_NAME) {
                            window.__tlLastCapturedSrc = val;
                          }
                        } catch (e) {}
                        return desc.set.call(this, val);
                      }
                    });
                  }
                }
              } catch (e) {}
            })();
        """.trimIndent()

        private fun buildProbeVideoScript(): String = """
            (function() {
              try {
                var mp = document.getElementById('movie_player') || document.querySelector('.html5-video-player');
                var isAd = !!(mp && mp.classList && mp.classList.contains('ad-showing'));
                var v = document.querySelector('video');
                if (v) {
                  v.muted = true;
                  v.volume = 0;
                  if (v.paused && !isAd && !window.__tlPlayTried) {
                    window.__tlPlayTried = true;
                    try { var p = v.play(); if (p && p.catch) p.catch(function(){}); } catch(_) {}
                    try {
                      if (!v.currentSrc && !v.src) {
                        var playBtn = document.querySelector('.ytp-large-play-button, .ytp-play-button, button[aria-label*="Play"]');
                        if (playBtn) playBtn.click();
                      }
                    } catch(_) {}
                  }
                } else if (!isAd && !window.__tlPlayTried) {
                  window.__tlPlayTried = true;
                  try {
                    var btn = document.querySelector('.ytp-large-play-button, .ytp-play-button, button[aria-label*="Play"]');
                    if (btn) btn.click();
                  } catch(_) {}
                }
                if (isAd) {
                  var skipBtn = document.querySelector('.ytp-skip-ad-button, .ytp-ad-skip-button-modern, .ytp-ad-skip-button');
                  if (skipBtn) try { skipBtn.click(); } catch(_) {}
                  return;
                }
                var title = '';
                var author = '';
                var duration = 0;
                try {
                  if (mp && typeof mp.getVideoData === 'function') {
                    var vd = mp.getVideoData();
                    if (vd) { title = vd.title || ''; author = vd.author || ''; }
                  }
                  if (mp && typeof mp.getDuration === 'function') {
                    duration = Math.floor(mp.getDuration() || 0);
                  }
                  if (!duration && v && v.duration && isFinite(v.duration)) {
                    duration = Math.floor(v.duration);
                  }
                } catch(_) {}

                var cand = '';
                if (v) {
                  var s = v.currentSrc || v.src || '';
                  if (s.indexOf('googlevideo.com/videoplayback') >= 0) cand = s;
                }
                if (!cand && window.__tlLastCapturedSrc) {
                  cand = window.__tlLastCapturedSrc;
                }
                if (!cand && mp && typeof mp.getPlayerResponse === 'function') {
                  var pr = mp.getPlayerResponse();
                  var fmts = pr && pr.streamingData && pr.streamingData.formats;
                  if (fmts && fmts.length) {
                    for (var i = 0; i < fmts.length; i++) {
                      if (fmts[i] && typeof fmts[i].url === 'string' && fmts[i].url.indexOf('googlevideo.com/videoplayback') >= 0) {
                        cand = fmts[i].url;
                        break;
                      }
                    }
                  }
                }
                if (cand && window.$JS_BRIDGE_NAME) {
                  if (v && !v.paused) try { v.pause(); } catch(_) {}
                  window.$JS_BRIDGE_NAME.onCapturedUrl(cand, title, author, duration);
                } else if ((title || author || duration > 0) && window.$JS_BRIDGE_NAME) {
                  window.$JS_BRIDGE_NAME.onMetaUpdate(title, author, duration);
                }
              } catch (e) {}
            })();
        """.trimIndent()

        private fun buildInPageFetchScript(
            token: String,
            streamUrl: String,
            knownTotalBytes: Long
        ): String {
            val safeToken = JSONObject.quote(token)
            val safeUrl = JSONObject.quote(streamUrl)
            return """
                (async function() {
                  var token = $safeToken;
                  var url = $safeUrl;
                  var knownTotal = $knownTotalBytes;
                  var bridge = window.$JS_BRIDGE_NAME;
                  if (!bridge) return;
                  function toB64(u8) {
                    var step = 0x8000;
                    var parts = [];
                    for (var i = 0; i < u8.length; i += step) {
                      parts.push(String.fromCharCode.apply(null, u8.subarray(i, i + step)));
                    }
                    return btoa(parts.join(''));
                  }
                  async function attemptFetch(credMode) {
                    var ctrl = new AbortController();
                    var resp = await fetch(url, { credentials: credMode, signal: ctrl.signal });
                    if (!resp.ok) {
                      throw new Error('HTTP ' + resp.status);
                    }
                    var cl = parseInt(resp.headers.get('content-length') || '0', 10) || 0;
                    var total = cl > 0 ? cl : knownTotal;
                    bridge.onStreamStart(token, total);
                    var reader = resp.body.getReader();
                    var bufList = [];
                    var bufLen = 0;
                    var flushThreshold = 96 * 1024;
                    var loaded = 0;
                    while (true) {
                      if (bridge.isAborted(token)) {
                        try { ctrl.abort(); } catch(_) {}
                        return false;
                      }
                      var step = await reader.read();
                      if (step.done) break;
                      if (step.value && step.value.length > 0) {
                        bufList.push(step.value);
                        bufLen += step.value.length;
                        loaded += step.value.length;
                        if (bufLen >= flushThreshold) {
                          var merged = new Uint8Array(bufLen);
                          var off = 0;
                          for (var i = 0; i < bufList.length; i++) {
                            merged.set(bufList[i], off);
                            off += bufList[i].length;
                          }
                          bufList = [];
                          bufLen = 0;
                          bridge.onStreamChunk(token, toB64(merged), total);
                        }
                      }
                    }
                    if (bufLen > 0) {
                      var mergedLast = new Uint8Array(bufLen);
                      var offLast = 0;
                      for (var j = 0; j < bufList.length; j++) {
                        mergedLast.set(bufList[j], offLast);
                        offLast += bufList[j].length;
                      }
                      bridge.onStreamChunk(token, toB64(mergedLast), total);
                    }
                    bridge.onStreamComplete(token, loaded);
                    return true;
                  }
                  try {
                    try {
                      await attemptFetch('omit');
                    } catch (err1) {
                      if (bridge.isAborted(token)) return;
                      await attemptFetch('include');
                    }
                  } catch (err2) {
                    bridge.onStreamError(token, (err2 && err2.message) ? err2.message : String(err2));
                  }
                })();
            """.trimIndent()
        }
    }
}
