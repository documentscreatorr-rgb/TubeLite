package com.example.ui.player

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.example.R
import com.example.TubeLiteApp
import com.example.data.local.VideoEntity
import com.example.databinding.ActivityOfflinePlayerBinding
import com.example.download.VideoDownloadManager
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import java.io.File

class OfflinePlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOfflinePlayerBinding
    private val app: TubeLiteApp get() = application as TubeLiteApp

    private var player: ExoPlayer? = null
    private var currentVideo: VideoEntity? = null
    private var videoId: String = ""

    private lateinit var offlineZoomController: LandscapeZoomController
    private lateinit var landscapeGestureController: LandscapeGestureController
    private var videoAspectRatio: Float = 16f / 9f

    private val handler = Handler(Looper.getMainLooper())
    private var controlsVisible = true
    private var isScrubbing = false
    private var isLocked = false
    private var isLandscape = false
    private var currentSpeedIndex = 1 // 1.0x
    private var hasAppliedInitialSeek = false
    private var lastDbPersistAtMs = 0L

    private val autoHideControlsRunnable = Runnable { setControlsVisible(false) }
    private val autoHideUnlockRunnable = Runnable { binding.btnUnlockOffline.isVisible = false }
    private val progressTicker = object : Runnable {
        override fun run() {
            val exo = player ?: return
            if (controlsVisible) {
                updateProgressUi()
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastDbPersistAtMs >= DB_PERSIST_INTERVAL_MS) {
                persistProgressSnapshot()
            }
            if (exo.isPlaying) {
                handler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        binding = ActivityOfflinePlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        videoId = intent.getStringExtra(EXTRA_VIDEO_ID).orEmpty()
        isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        applySystemBarInsets()
        syncSystemBars()
        setupZoomAndGestureControllers()
        setupControls()
        setupGestureOverlay()
        syncZoomAndGestureFlags()
        loadVideoAndStartPlayer()
    }

    private fun applySystemBarInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.offlinePlayerRoot) { _, windowInsets ->
            val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            val bars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            // Keep Zoom-to-Fill & video viewport strictly below/clear of the punch-hole camera cutout.
            binding.offlineZoomContainer.updateLayoutParams<ViewGroup.MarginLayoutParams> {
                leftMargin = cutout.left
                topMargin = cutout.top
                rightMargin = cutout.right
                bottomMargin = cutout.bottom
            }
            if (isLandscape) {
                binding.controlsOverlay.updatePadding(left = bars.left, right = bars.right, top = cutout.top, bottom = cutout.bottom)
            } else {
                binding.controlsOverlay.updatePadding(left = bars.left, right = bars.right, top = bars.top, bottom = bars.bottom)
            }
            windowInsets
        }
    }

    private fun syncSystemBars() {
        val controller = WindowCompat.getInsetsController(window, binding.offlinePlayerRoot)
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        if (isLandscape) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        binding.btnFullscreen.setImageResource(
            if (isLandscape) R.drawable.ic_fullscreen_exit else R.drawable.ic_expand
        )
        ViewCompat.requestApplyInsets(binding.offlinePlayerRoot)
    }

    private fun setupControls() {
        binding.btnBack.setOnClickListener { finish() }

        binding.btnPlayPause.setOnClickListener {
            val exo = player ?: return@setOnClickListener
            if (exo.playbackState == Player.STATE_ENDED) {
                exo.seekTo(0L)
                exo.play()
            } else if (exo.isPlaying) {
                exo.pause()
            } else {
                exo.play()
            }
            scheduleControlsAutoHide()
        }

        binding.btnRewind10.setOnClickListener {
            seekRelative(-10_000L)
            flashDoubleTapBadge(forward = false)
            scheduleControlsAutoHide()
        }

        binding.btnForward10.setOnClickListener {
            seekRelative(10_000L)
            flashDoubleTapBadge(forward = true)
            scheduleControlsAutoHide()
        }

        val initialSpeed = app.repository.appSettings.value.defaultPlaybackSpeed
        currentSpeedIndex = SPEED_STEPS.indexOfFirst { kotlin.math.abs(it - initialSpeed) < 0.05f }
            .takeIf { it >= 0 } ?: 1
        updateSpeedLabel()
        binding.btnSpeed.setOnClickListener {
            currentSpeedIndex = (currentSpeedIndex + 1) % SPEED_STEPS.size
            val nextSpeed = SPEED_STEPS[currentSpeedIndex]
            player?.setPlaybackSpeed(nextSpeed)
            updateSpeedLabel()
            scheduleControlsAutoHide()
        }

        binding.btnResizeMode.setOnClickListener {
            if (::offlineZoomController.isInitialized) {
                offlineZoomController.toggleOriginalAndFill()
            }
            scheduleControlsAutoHide()
        }

        binding.btnFullscreen.setOnClickListener {
            requestedOrientation = if (isLandscape) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            scheduleControlsAutoHide()
        }

        binding.btnLockScreen.setOnClickListener {
            setScreenLocked(true)
        }

        binding.offlineLockShield.setOnClickListener {
            if (!isLocked) return@setOnClickListener
            val showing = binding.btnUnlockOffline.isVisible
            binding.btnUnlockOffline.isVisible = !showing
            handler.removeCallbacks(autoHideUnlockRunnable)
            if (!showing) {
                handler.postDelayed(autoHideUnlockRunnable, 2200L)
            }
        }

        binding.btnUnlockOffline.setOnClickListener {
            setScreenLocked(false)
        }

        binding.btnSaveToDevice.setOnClickListener {
            val item = currentVideo ?: return@setOnClickListener
            lifecycleScope.launch {
                val res = app.downloadManager.exportToDeviceDownloads(item)
                res.onSuccess { fileName ->
                    Snackbar.make(
                        binding.offlinePlayerRoot,
                        getString(R.string.msg_saved_to_device_downloads, fileName),
                        Snackbar.LENGTH_SHORT
                    ).show()
                }.onFailure {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        shareOfflineItem(item)
                    } else {
                        Snackbar.make(
                            binding.offlinePlayerRoot,
                            getString(R.string.msg_save_to_device_failed),
                            Snackbar.LENGTH_SHORT
                        ).show()
                    }
                }
            }
            scheduleControlsAutoHide()
        }

        binding.btnShareFile.setOnClickListener {
            val item = currentVideo ?: return@setOnClickListener
            shareOfflineItem(item)
            scheduleControlsAutoHide()
        }

        binding.btnRetryDownload.setOnClickListener {
            val item = currentVideo
            if (item != null) {
                app.downloadManager.resumeOrRetryDownload(item)
                Toast.makeText(this, getString(R.string.msg_download_resumed), Toast.LENGTH_SHORT).show()
            }
            finish()
        }

        binding.btnCloseError.setOnClickListener { finish() }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val dur = player?.duration?.takeIf { it > 0L } ?: return
                val targetMs = (dur * progress.toLong()) / 1000L
                binding.tvPosition.text = formatTimeMs(targetMs)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isScrubbing = true
                handler.removeCallbacks(autoHideControlsRunnable)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isScrubbing = false
                val dur = player?.duration?.takeIf { it > 0L } ?: return
                val pct = seekBar?.progress ?: 0
                val targetMs = (dur * pct.toLong()) / 1000L
                player?.seekTo(targetMs)
                scheduleControlsAutoHide()
            }
        })
    }

    private fun setupZoomAndGestureControllers() {
        offlineZoomController = LandscapeZoomController(
            binding = binding.offlineZoomHud,
            onApplyZoomToWeb = { scale, panNormX, panNormY, animated ->
                applyZoomToPlayerView(scale, panNormX, panNormY, animated)
            },
            onQueryFillScale = { callback ->
                callback(computeFillScale())
            },
            onZoomStateChanged = { _, isZoomedOrFilled ->
                syncResizeModeIcon(isZoomedOrFilled)
            }
        )
        offlineZoomController.setup()

        landscapeGestureController = LandscapeGestureController(
            context = this,
            window = window,
            brightnessBinding = binding.brightnessVerticalHud,
            volumeBinding = binding.volumeVerticalHud,
            seekPreviewPill = binding.tvSeekPreviewPill,
            audioSessionIdProvider = { player?.audioSessionId ?: 0 }
        )

        binding.offlineZoomContainer.currentScaleProvider = { offlineZoomController.scale }
        binding.offlineZoomContainer.fillScaleProvider = { offlineZoomController.fillScale }
        binding.offlineZoomContainer.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                if (::offlineZoomController.isInitialized && offlineZoomController.isActive) {
                    offlineZoomController.refreshFillScale()
                }
            }
        }
        binding.offlineZoomContainer.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit

            override fun onPinchScale(scaleFactor: Float) {
                offlineZoomController.applyPinchScaleFactor(scaleFactor)
            }

            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) {
                offlineZoomController.applyPanDelta(deltaNormX, deltaNormY)
            }

            override fun onGestureEnd() {
                offlineZoomController.onGestureEnd()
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

            override fun onSeekGestureStart() {
                val exo = player ?: return
                val curSec = (exo.currentPosition / 1000L).toInt().coerceAtLeast(0)
                val durSec = (exo.duration / 1000L).toInt().coerceAtLeast(0)
                landscapeGestureController.beginSeekGesture(
                    cachedSec = curSec,
                    cachedDurationSec = durSec,
                    anchorIsLive = true
                )
                isScrubbing = true
                handler.removeCallbacks(autoHideControlsRunnable)
            }

            override fun onSeekGestureDelta(totalDxNorm: Float) {
                val targetSec = landscapeGestureController.adjustSeekBy(totalDxNorm)
                if (targetSec != null) {
                    updateScrubPreviewUi(targetSec)
                }
            }

            override fun onSeekGestureEnd(commit: Boolean) {
                isScrubbing = false
                val targetSec = landscapeGestureController.finishSeekGesture(commit)
                if (targetSec != null) {
                    player?.seekTo(targetSec * 1000L)
                    updateProgressUi()
                }
                scheduleControlsAutoHide()
            }
        }
    }

    private fun setupGestureOverlay() {
        val detector = GestureDetector(
            this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (!isLocked) {
                        setControlsVisible(!controlsVisible)
                    }
                    return true
                }

                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (isLocked) return true
                    val width = binding.gestureSurface.width.coerceAtLeast(1)
                    val forward = e.x >= width * 0.5f
                    seekRelative(if (forward) 10_000L else -10_000L)
                    flashDoubleTapBadge(forward)
                    return true
                }
            }
        )
        binding.gestureSurface.setOnTouchListener { _, event ->
            detector.onTouchEvent(event)
            true
        }
    }

    private fun computeFillScale(): Float {
        val w = binding.offlineZoomContainer.width.toFloat()
        val h = binding.offlineZoomContainer.height.toFloat()
        if (w <= 0f || h <= 0f || videoAspectRatio <= 0f) return 1.25f
        val hostAspect = w / h
        val raw = maxOf(hostAspect / videoAspectRatio, videoAspectRatio / hostAspect)
        return raw.takeIf { it.isFinite() && it >= 1.05f }
            ?.coerceAtMost(LandscapeZoomController.MAX_SCALE)
            ?: 1.25f
    }

    private fun applyZoomToPlayerView(
        scale: Float,
        panNormX: Float,
        panNormY: Float,
        animated: Boolean
    ) {
        val view = binding.playerView
        val w = binding.offlineZoomContainer.width.toFloat().coerceAtLeast(view.width.toFloat())
        val h = binding.offlineZoomContainer.height.toFloat().coerceAtLeast(view.height.toFloat())
        val tx = panNormX * w
        val ty = panNormY * h
        view.animate().cancel()
        if (animated) {
            view.animate()
                .scaleX(scale)
                .scaleY(scale)
                .translationX(tx)
                .translationY(ty)
                .setDuration(220L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } else {
            view.scaleX = scale
            view.scaleY = scale
            view.translationX = tx
            view.translationY = ty
        }
    }

    private fun syncResizeModeIcon(isZoomedOrFilled: Boolean) {
        binding.btnResizeMode.setImageResource(
            if (isZoomedOrFilled) R.drawable.ic_zoom_out else R.drawable.ic_zoom_in
        )
    }

    private fun syncZoomAndGestureFlags() {
        val hasPlayableVideo = player != null && !binding.errorOverlay.isVisible
        val active = hasPlayableVideo && !isLocked
        binding.offlineZoomContainer.zoomEnabled = active
        binding.offlineZoomContainer.landscapeGesturesEnabled = active
        binding.offlineZoomContainer.seekGestureEnabled = active
        binding.offlineZoomContainer.portraitMinimizeEnabled = false
        if (::offlineZoomController.isInitialized) {
            offlineZoomController.setHudSuppressed(!active)
            if (active && !offlineZoomController.isActive) {
                offlineZoomController.activate(showHudImmediately = false)
            } else if (!hasPlayableVideo && offlineZoomController.isActive) {
                offlineZoomController.deactivate(resetZoom = true)
            } else if (active) {
                offlineZoomController.refreshFillScale()
            }
        }
        if (isLocked && ::landscapeGestureController.isInitialized) {
            landscapeGestureController.hideImmediate()
        }
    }

    private fun updateScrubPreviewUi(targetSec: Int) {
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val targetMs = (targetSec.toLong() * 1000L).coerceIn(0L, dur.takeIf { it > 0L } ?: Long.MAX_VALUE)
        binding.tvPosition.text = formatTimeMs(targetMs)
        if (dur > 0L) {
            binding.seekBar.progress = ((targetMs * 1000L) / dur).toInt().coerceIn(0, 1000)
        }
    }

    private fun loadVideoAndStartPlayer() {
        if (videoId.isBlank()) {
            showMissingFileError(getString(R.string.msg_offline_file_missing))
            return
        }
        lifecycleScope.launch {
            val entity = app.repository.getVideoById(videoId)
            if (entity == null || !entity.hasPlayableOfflineFile()) {
                currentVideo = entity
                showMissingFileError(getString(R.string.msg_offline_file_missing))
                return@launch
            }
            currentVideo = entity
            binding.errorOverlay.isVisible = false
            binding.tvVideoTitle.text = entity.title.ifBlank { getString(R.string.default_video_title) }
            val videoFile = File(entity.localFilePath)
            val companionAudio = VideoDownloadManager.findCompanionAudioFile(videoFile)
            val sizeLabel = if (entity.totalBytes > 0L) {
                VideoDownloadManager.formatBytes(entity.totalBytes)
            } else {
                VideoDownloadManager.formatBytes(videoFile.length() + (companionAudio?.length() ?: 0L))
            }
            val metaParts = buildList {
                if (entity.channelName.isNotBlank()) add(entity.channelName)
                add(getString(R.string.offline_player_badge, entity.downloadQuality.ifBlank { "HD" }))
                add(sizeLabel)
            }
            binding.tvOfflineMeta.text = metaParts.joinToString(" • ")
            binding.btnSaveToDevice.isVisible = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

            initExoPlayer(entity)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun initExoPlayer(entity: VideoEntity) {
        releasePlayer()
        val videoFile = File(entity.localFilePath)
        val companionAudio = VideoDownloadManager.findCompanionAudioFile(videoFile)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                10_000,
                25_000,
                1_200,
                2_500
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val exo = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .build().also { instance ->
            player = instance
            binding.playerView.player = instance
            instance.setPlaybackSpeed(SPEED_STEPS[currentSpeedIndex])
            instance.repeatMode = if (app.repository.appSettings.value.loopVideoEnabled) {
                Player.REPEAT_MODE_ONE
            } else {
                Player.REPEAT_MODE_OFF
            }
            instance.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    binding.loadingProgress.isVisible = playbackState == Player.STATE_BUFFERING
                    if (playbackState == Player.STATE_READY && !hasAppliedInitialSeek) {
                        hasAppliedInitialSeek = true
                        val resumeSec = entity.lastPositionSec
                        if (entity.hasIncompleteProgress() && resumeSec >= VideoEntity.MIN_RESUME_SECONDS) {
                            instance.seekTo(resumeSec * 1000L)
                        }
                        updateProgressUi()
                    }
                    if (playbackState == Player.STATE_ENDED) {
                        setControlsVisible(true)
                        persistProgressSnapshot(forceCompleted = true)
                    }
                    syncPlayPauseIcon()
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    syncPlayPauseIcon()
                    updateKeepScreenOn(isPlaying)
                    handler.removeCallbacks(progressTicker)
                    if (isPlaying) {
                        handler.post(progressTicker)
                        scheduleControlsAutoHide()
                    } else {
                        updateProgressUi()
                        persistProgressSnapshot()
                    }
                }

                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width > 0 && videoSize.height > 0) {
                        val ratio = (videoSize.width.toFloat() * videoSize.pixelWidthHeightRatio) /
                            videoSize.height.toFloat()
                        if (ratio.isFinite() && ratio > 0.1f) {
                            videoAspectRatio = ratio
                            if (::offlineZoomController.isInitialized && offlineZoomController.isActive) {
                                offlineZoomController.refreshFillScale()
                            }
                        }
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    showMissingFileError(error.localizedMessage ?: getString(R.string.msg_offline_file_missing))
                }
            })
            if (companionAudio != null && companionAudio.exists()) {
                val dsFactory = DefaultDataSource.Factory(this)
                val progressiveFactory = ProgressiveMediaSource.Factory(dsFactory)
                val videoSource = progressiveFactory.createMediaSource(MediaItem.fromUri(Uri.fromFile(videoFile)))
                val audioSource = progressiveFactory.createMediaSource(MediaItem.fromUri(Uri.fromFile(companionAudio)))
                instance.setMediaSource(MergingMediaSource(true, videoSource, audioSource))
            } else {
                instance.setMediaItem(MediaItem.fromUri(Uri.fromFile(videoFile)))
            }
            instance.prepare()
            instance.playWhenReady = true
        }
        syncZoomAndGestureFlags()
        syncPlayPauseIcon()
        scheduleControlsAutoHide()
    }

    private fun showMissingFileError(message: String) {
        binding.controlsOverlay.isVisible = false
        binding.loadingProgress.isVisible = false
        binding.tvErrorMessage.text = message
        binding.errorOverlay.isVisible = true
        syncZoomAndGestureFlags()
    }

    private fun shareOfflineItem(item: VideoEntity) {
        val intent = app.downloadManager.buildShareOfflineIntent(item)
        if (intent == null) {
            Snackbar.make(binding.offlinePlayerRoot, R.string.msg_offline_file_missing, Snackbar.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent.createChooser(intent, getString(R.string.action_share_offline_file)))
        }.onFailure {
            Snackbar.make(binding.offlinePlayerRoot, R.string.msg_external_link_error, Snackbar.LENGTH_SHORT).show()
        }
    }

    private fun setScreenLocked(locked: Boolean) {
        isLocked = locked
        binding.offlineZoomContainer.cancelActiveGesture()
        binding.offlineLockShield.isVisible = locked
        handler.removeCallbacks(autoHideUnlockRunnable)
        if (locked) {
            setControlsVisible(false)
            binding.btnUnlockOffline.isVisible = true
            handler.postDelayed(autoHideUnlockRunnable, 2000L)
        } else {
            binding.btnUnlockOffline.isVisible = false
            setControlsVisible(true)
        }
        syncZoomAndGestureFlags()
    }

    private fun setControlsVisible(visible: Boolean) {
        controlsVisible = visible
        binding.controlsOverlay.isVisible = visible
        handler.removeCallbacks(autoHideControlsRunnable)
        if (visible) {
            updateProgressUi()
            scheduleControlsAutoHide()
        }
    }

    private fun scheduleControlsAutoHide() {
        handler.removeCallbacks(autoHideControlsRunnable)
        if (controlsVisible && player?.isPlaying == true && !isScrubbing && !isLocked) {
            handler.postDelayed(autoHideControlsRunnable, 3500L)
        }
    }

    private fun seekRelative(deltaMs: Long) {
        val exo = player ?: return
        val dur = exo.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
        val target = (exo.currentPosition + deltaMs).coerceIn(0L, dur)
        exo.seekTo(target)
        updateProgressUi()
    }

    private fun flashDoubleTapBadge(forward: Boolean) {
        val view = if (forward) binding.tvDoubleTapForward else binding.tvDoubleTapRewind
        view.animate().cancel()
        view.alpha = 1f
        view.isVisible = true
        view.animate()
            .alpha(0f)
            .setStartDelay(450L)
            .setDuration(220L)
            .withEndAction {
                view.isVisible = false
                view.alpha = 1f
            }
            .start()
    }

    private fun syncPlayPauseIcon() {
        val playing = player?.isPlaying == true
        binding.btnPlayPause.setImageResource(
            if (playing) R.drawable.ic_pause else R.drawable.ic_play_arrow
        )
    }

    private fun updateSpeedLabel() {
        val s = SPEED_STEPS[currentSpeedIndex]
        val formatted = if (s == 1.0f || s == 2.0f) {
            "${s.toInt()}"
        } else {
            s.toString()
        }
        binding.btnSpeed.text = getString(R.string.speed_label_format, formatted)
    }

    private fun updateProgressUi() {
        val exo = player ?: return
        val dur = exo.duration.coerceAtLeast(0L)
        val pos = exo.currentPosition.coerceAtLeast(0L)
        binding.tvDuration.text = formatTimeMs(dur)
        if (!isScrubbing) {
            binding.tvPosition.text = formatTimeMs(pos)
            binding.seekBar.progress = if (dur > 0L) ((pos * 1000L) / dur).toInt().coerceIn(0, 1000) else 0
        }
    }

    private fun persistProgressSnapshot(forceCompleted: Boolean = false) {
        val exo = player ?: return
        val id = currentVideo?.videoId ?: return
        lastDbPersistAtMs = SystemClock.uptimeMillis()
        val durSec = (exo.duration / 1000L).toInt().coerceAtLeast(0)
        val posSec = if (forceCompleted && durSec > 0) durSec else (exo.currentPosition / 1000L).toInt().coerceAtLeast(0)
        lifecycleScope.launch {
            app.repository.saveOfflinePlaybackPosition(id, posSec, durSec)
        }
    }

    private fun updateKeepScreenOn(playing: Boolean) {
        val keep = playing && app.repository.appSettings.value.keepScreenOnEnabled
        if (keep) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun formatTimeMs(ms: Long): String {
        val totalSec = (ms / 1000L).toInt().coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(java.util.Locale.US, "%d:%02d", m, s)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        isLandscape = newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE
        syncSystemBars()
        binding.offlineZoomContainer.post {
            if (!isFinishing && !isDestroyed && ::offlineZoomController.isInitialized && offlineZoomController.isActive) {
                offlineZoomController.refreshFillScale()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (player?.isPlaying == true) {
            handler.removeCallbacks(progressTicker)
            handler.post(progressTicker)
        } else {
            updateProgressUi()
        }
    }

    override fun onPause() {
        persistProgressSnapshot()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || !isInPictureInPictureMode) {
            player?.pause()
        }
        super.onPause()
    }

    override fun onStop() {
        handler.removeCallbacks(progressTicker)
        persistProgressSnapshot()
        super.onStop()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (::landscapeGestureController.isInitialized) {
            landscapeGestureController.release()
        }
        if (::offlineZoomController.isInitialized) {
            offlineZoomController.deactivate(resetZoom = false)
        }
        releasePlayer()
        super.onDestroy()
    }

    private fun releasePlayer() {
        binding.playerView.player = null
        player?.release()
        player = null
    }

    companion object {
        private const val EXTRA_VIDEO_ID = "extra_video_id"
        private const val PROGRESS_TICK_MS = 1000L
        private const val DB_PERSIST_INTERVAL_MS = 12_000L
        private val SPEED_STEPS = floatArrayOf(0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

        fun createIntent(context: Context, videoId: String): Intent {
            return Intent(context, OfflinePlayerActivity::class.java).apply {
                putExtra(EXTRA_VIDEO_ID, videoId)
            }
        }
    }
}
