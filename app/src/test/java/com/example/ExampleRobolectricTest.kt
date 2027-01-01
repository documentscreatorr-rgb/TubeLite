package com.example

import android.app.Activity
import android.content.Context
import android.content.res.Configuration
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows
import com.example.adblock.AdBlockEngine
import com.example.databinding.ActivityMainBinding
import com.example.databinding.LayoutLandscapeZoomHudBinding
import com.example.databinding.LayoutVerticalGestureMeterBinding
import com.example.ui.player.LandscapeGestureController
import com.example.ui.player.LandscapeLockController
import com.example.ui.player.LandscapeZoomController
import com.example.ui.player.WatchMiniPlayerController
import com.example.ui.player.WatchPlayerState
import com.example.ui.player.ZoomableFrameLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @Test
    fun `read string from context`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertTrue("Expected non-blank app_name", appName.isNotBlank())
    }

    @Test
    fun `zoomable layout intercepts brightness volume and horizontal seek even if child disallows intercept`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = true
            landscapeGesturesEnabled = true
            seekGestureEnabled = true
        }
        val child = FrameLayout(activity)
        container.addView(child, FrameLayout.LayoutParams(1000, 500))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1000, 500)

        var brightnessStarts = 0
        var volumeStarts = 0
        var seekStarts = 0
        var lastSeekDx = 0f
        var seekCommitted = false

        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit
            override fun onPinchScale(scaleFactor: Float) = Unit
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) = Unit
            override fun onGestureEnd() = Unit
            override fun onBrightnessGestureStart() { brightnessStarts++ }
            override fun onVolumeGestureStart() { volumeStarts++ }
            override fun onSeekGestureStart() { seekStarts++ }
            override fun onSeekGestureDelta(totalDxNorm: Float) { lastSeekDx = totalDxNorm }
            override fun onSeekGestureEnd(commit: Boolean) { seekCommitted = commit }
        }

        // Simulate child WebView calling requestDisallowInterceptTouchEvent(true)
        child.parent.requestDisallowInterceptTouchEvent(true)

        val t = SystemClock.uptimeMillis()
        // 1. Horizontal seek swipe across center
        val downSeek = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 300f, 250f, 0)
        container.onInterceptTouchEvent(downSeek)
        val moveSeek = MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_MOVE, 500f, 252f, 0)
        assertTrue(container.onInterceptTouchEvent(moveSeek))
        container.onTouchEvent(moveSeek)
        val upSeek = MotionEvent.obtain(t, t + 80, MotionEvent.ACTION_UP, 500f, 252f, 0)
        container.onTouchEvent(upSeek)

        assertEquals(1, seekStarts)
        assertTrue(lastSeekDx > 0.15f)
        assertTrue(seekCommitted)

        // 2. Left-side vertical swipe -> Brightness
        val downBright = MotionEvent.obtain(t + 200, t + 200, MotionEvent.ACTION_DOWN, 120f, 280f, 0)
        container.onInterceptTouchEvent(downBright)
        val moveBright = MotionEvent.obtain(t + 200, t + 240, MotionEvent.ACTION_MOVE, 122f, 160f, 0)
        assertTrue(container.onInterceptTouchEvent(moveBright))
        assertEquals(1, brightnessStarts)

        // 3. Right-side vertical swipe -> Volume
        val downVol = MotionEvent.obtain(t + 400, t + 400, MotionEvent.ACTION_DOWN, 880f, 280f, 0)
        container.onInterceptTouchEvent(downVol)
        val moveVol = MotionEvent.obtain(t + 400, t + 440, MotionEvent.ACTION_MOVE, 880f, 160f, 0)
        assertTrue(container.onInterceptTouchEvent(moveVol))
        assertEquals(1, volumeStarts)
    }

    @Test
    fun `landscape gesture controller renders vertical left brightness, vertical right volume boost, and waits for live anchor on forward seek`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val inflater = LayoutInflater.from(activity)
        val brightnessBinding = LayoutVerticalGestureMeterBinding.inflate(inflater)
        val volumeBinding = LayoutVerticalGestureMeterBinding.inflate(inflater)
        val seekPill = android.widget.TextView(activity).apply { visibility = View.GONE }

        val controller = LandscapeGestureController(
            context = activity,
            window = activity.window,
            brightnessBinding = brightnessBinding,
            volumeBinding = volumeBinding,
            seekPreviewPill = seekPill
        )

        controller.beginBrightnessGesture()
        controller.adjustBrightnessBy(0.30f)
        assertTrue(brightnessBinding.verticalMeterRoot.isVisible)
        assertFalse(volumeBinding.verticalMeterRoot.isVisible)
        assertTrue(brightnessBinding.tvVerticalPercent.text.toString().endsWith("%"))
        assertTrue(brightnessBinding.verticalTrackFill.layoutParams.height > 0)

        controller.beginVolumeGesture()
        controller.adjustVolumeBy(1.5f)
        assertTrue(volumeBinding.verticalMeterRoot.isVisible)
        assertFalse(brightnessBinding.verticalMeterRoot.isVisible)
        assertTrue(volumeBinding.tvVerticalTag.isVisible)
        assertTrue(volumeBinding.tvVerticalPercent.text.toString().endsWith("%"))
        assertTrue(volumeBinding.verticalTrackFill.layoutParams.height > 0)

        // Before live anchor arrives, forward swipe does NOT emit a bogus 0-anchored target
        val sessionId = controller.beginSeekGesture(cachedSec = 0, cachedDurationSec = 0, anchorIsLive = false)
        assertFalse(brightnessBinding.verticalMeterRoot.isVisible)
        assertFalse(volumeBinding.verticalMeterRoot.isVisible)
        assertEquals(null, controller.adjustSeekBy(totalDxNorm = 0.25f))

        // Once live anchor (180s / 600s) arrives, forward swipe advances cleanly ahead of 180s
        assertEquals(null, controller.updateSeekAnchor(sessionId, liveCurrentSec = 180, liveDurationSec = 600))
        val target = controller.adjustSeekBy(totalDxNorm = 0.25f)!!
        assertTrue(target > 180)
        assertTrue(seekPill.isVisible)
        assertTrue(seekPill.text.toString().contains("+"))

        val committed = controller.finishSeekGesture(commit = true)
        assertEquals(target, committed)
    }

    @Test
    fun `zoom controller shows Zoom to fill then percentage above fill and unlocks pan only beyond fill`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val zoomBinding = LayoutLandscapeZoomHudBinding.inflate(LayoutInflater.from(activity))
        val applied = mutableListOf<Triple<Float, Float, Float>>()
        val controller = LandscapeZoomController(
            binding = zoomBinding,
            onApplyZoomToWeb = { s, px, py, _ -> applied.add(Triple(s, px, py)) },
            onQueryFillScale = { cb -> cb(1.30f) }
        )
        controller.setup()
        assertFalse(zoomBinding.zoomHudRoot.isVisible)
        assertFalse(zoomBinding.tvZoomStatusBadge.isVisible)

        controller.activate(showHudImmediately = false)
        // Zoom to fill (~1.30f): shows "Zoom to fill" badge and blocks panning
        controller.applyPinchScaleFactor(1.30f)
        assertTrue(zoomBinding.zoomHudRoot.isVisible)
        assertTrue(zoomBinding.tvZoomStatusBadge.isVisible)
        assertEquals(activity.getString(R.string.zoom_badge_to_fill), zoomBinding.tvZoomStatusBadge.text.toString())

        applied.clear()
        controller.applyPanDelta(0.25f, 0.25f)
        assertTrue("Panning must stay locked at or below Zoom-to-fill", applied.isEmpty())

        // Zoom beyond fill (1.30 * 1.30 = 1.69 -> 169%): shows percentage and unlocks panning
        controller.applyPinchScaleFactor(1.30f)
        assertTrue(zoomBinding.tvZoomStatusBadge.isVisible)
        assertEquals("169%", zoomBinding.tvZoomStatusBadge.text.toString())

        applied.clear()
        controller.applyPanDelta(0.15f, -0.10f)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, applied.size)
        assertTrue(applied.first().second != 0f)
        assertTrue(applied.first().third != 0f)

        controller.setHudSuppressed(true)
        assertFalse(zoomBinding.zoomHudRoot.isVisible)
        assertFalse(zoomBinding.tvZoomStatusBadge.isVisible)
    }

    @Test
    fun `zoomable layout blocks 1-finger pan until zoomed strictly past fill scale`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var currentScale = 1.30f
        var panCalls = 0
        var seekCalls = 0
        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = true
            landscapeGesturesEnabled = true
            seekGestureEnabled = true
            currentScaleProvider = { currentScale }
            fillScaleProvider = { 1.30f }
        }
        container.addView(FrameLayout(activity), FrameLayout.LayoutParams(1000, 500))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1000, 500)
        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit
            override fun onPinchScale(scaleFactor: Float) = Unit
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) { panCalls++ }
            override fun onGestureEnd() = Unit
            override fun onSeekGestureDelta(totalDxNorm: Float) { seekCalls++ }
        }

        val t = SystemClock.uptimeMillis()
        // At exactly fillScale (1.30f), horizontal swipe seeks and does NOT pan
        container.onInterceptTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 400f, 250f, 0))
        container.onInterceptTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, 560f, 252f, 0))
        container.onTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, 560f, 252f, 0))
        assertEquals(0, panCalls)
        assertTrue(seekCalls > 0)

        // Zoomed past fill (1.65f > 1.30f + 0.03f): 1-finger drag pans smoothly
        currentScale = 1.65f
        seekCalls = 0
        container.onInterceptTouchEvent(MotionEvent.obtain(t + 200, t + 200, MotionEvent.ACTION_DOWN, 400f, 250f, 0))
        assertTrue(container.onInterceptTouchEvent(MotionEvent.obtain(t + 200, t + 230, MotionEvent.ACTION_MOVE, 560f, 290f, 0)))
        container.onTouchEvent(MotionEvent.obtain(t + 200, t + 250, MotionEvent.ACTION_MOVE, 600f, 310f, 0))
        container.onTouchEvent(MotionEvent.obtain(t + 200, t + 280, MotionEvent.ACTION_UP, 600f, 310f, 0))
        assertTrue(panCalls > 0)
        assertEquals(0, seekCalls)
    }

    @Test
    fun `zoomable layout lets vertical swipes pass straight to WebView when landscape gestures are disabled for settings`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = false
            landscapeGesturesEnabled = false
            seekGestureEnabled = false
            portraitMinimizeEnabled = false
        }
        val child = FrameLayout(activity)
        container.addView(child, FrameLayout.LayoutParams(1000, 500))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1000, 500)

        var brightnessStarts = 0
        var volumeStarts = 0
        var seekStarts = 0
        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit
            override fun onPinchScale(scaleFactor: Float) = Unit
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) = Unit
            override fun onGestureEnd() = Unit
            override fun onBrightnessGestureStart() { brightnessStarts++ }
            override fun onVolumeGestureStart() { volumeStarts++ }
            override fun onSeekGestureStart() { seekStarts++ }
        }

        val t = SystemClock.uptimeMillis()
        val downLeft = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 150f, 300f, 0)
        assertFalse(container.onInterceptTouchEvent(downLeft))
        val moveLeft = MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_MOVE, 150f, 140f, 0)
        assertFalse(container.onInterceptTouchEvent(moveLeft))

        val downRight = MotionEvent.obtain(t + 100, t + 100, MotionEvent.ACTION_DOWN, 850f, 300f, 0)
        assertFalse(container.onInterceptTouchEvent(downRight))
        val moveRight = MotionEvent.obtain(t + 100, t + 140, MotionEvent.ACTION_MOVE, 850f, 140f, 0)
        assertFalse(container.onInterceptTouchEvent(moveRight))

        assertEquals(0, brightnessStarts)
        assertEquals(0, volumeStarts)
        assertEquals(0, seekStarts)
    }

    @Test
    fun `landscape lock controller toggles visibility on tap and locks or unlocks via shield and lock icon`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val lockButton = ImageButton(activity).apply { visibility = View.GONE }
        val lockShield = View(activity).apply { visibility = View.GONE }
        val lockEvents = mutableListOf<Boolean>()

        val controller = LandscapeLockController(lockButton, lockShield) { locked ->
            lockEvents.add(locked)
        }
        controller.setup()
        controller.setAvailability(true)

        // Tap video -> button appears; tap again -> hides
        controller.toggleButtonVisibility()
        assertTrue(controller.isButtonShowing)
        assertTrue(lockButton.isVisible)
        controller.toggleButtonVisibility()
        assertFalse(controller.isButtonShowing)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350))
        assertFalse(lockButton.isVisible)

        // Tap video -> tap lock icon -> locks & engages shield
        controller.toggleButtonVisibility()
        assertTrue(lockButton.isVisible)
        lockButton.performClick()
        assertTrue(controller.isLocked)
        assertTrue(lockShield.isVisible)
        assertEquals(listOf(true), lockEvents)

        // Tap shield when button hidden -> reveals lock button
        controller.hideButtonImmediately()
        assertFalse(lockButton.isVisible)
        lockShield.performClick()
        assertTrue(lockButton.isVisible)

        // Tap lock button again -> unlocks & hides shield
        lockButton.performClick()
        assertFalse(controller.isLocked)
        assertFalse(lockShield.isVisible)
        assertEquals(listOf(true, false), lockEvents)
    }

    @Test
    fun `zoomable layout passes single taps through to watchWebView in portrait expanded mode`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = false
            landscapeGesturesEnabled = false
            portraitMinimizeEnabled = true
            seekGestureEnabled = true
        }
        val child = FrameLayout(activity)
        container.addView(child, FrameLayout.LayoutParams(1080, 1920))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1080, 1920)

        var minimizeStarted = 0
        var seekStarted = 0
        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit
            override fun onPinchScale(scaleFactor: Float) = Unit
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) = Unit
            override fun onGestureEnd() = Unit
            override fun onPortraitMinimizeStart() { minimizeStarted++ }
            override fun onSeekGestureStart() { seekStarted++ }
        }

        val t = SystemClock.uptimeMillis()
        // Tap center of portrait video player & fullscreen corner -> must NOT be intercepted
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 540f, 320f, 0)))
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_MOVE, 542f, 322f, 0)))
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, 542f, 322f, 0)))

        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t + 150, t + 150, MotionEvent.ACTION_DOWN, 1010f, 560f, 0)))
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t + 150, t + 190, MotionEvent.ACTION_UP, 1010f, 560f, 0)))

        assertEquals(0, minimizeStarted)
        assertEquals(0, seekStarted)
    }

    @Test
    fun `two-finger pinch in ZoomableFrameLayout drives LandscapeZoomController beyond Zoom to fill`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val zoomBinding = LayoutLandscapeZoomHudBinding.inflate(LayoutInflater.from(activity))
        val applied = mutableListOf<Triple<Float, Float, Float>>()
        val zoomController = LandscapeZoomController(
            binding = zoomBinding,
            onApplyZoomToWeb = { s, px, py, _ -> applied.add(Triple(s, px, py)) },
            onQueryFillScale = { cb -> cb(1.30f) }
        )
        zoomController.setup()
        zoomController.activate(showHudImmediately = false)

        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = true
            landscapeGesturesEnabled = true
            seekGestureEnabled = true
            currentScaleProvider = { zoomController.scale }
            fillScaleProvider = { zoomController.fillScale }
        }
        container.addView(FrameLayout(activity), FrameLayout.LayoutParams(1200, 600))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1200, 600)
        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit
            override fun onPinchScale(scaleFactor: Float) = zoomController.applyPinchScaleFactor(scaleFactor)
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) = zoomController.applyPanDelta(deltaNormX, deltaNormY)
            override fun onGestureEnd() = zoomController.onGestureEnd()
        }

        val t = SystemClock.uptimeMillis()
        val pProps = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )
        fun twoFingerEvent(action: Int, dt: Long, x0: Float, y0: Float, x1: Float, y1: Float): MotionEvent {
            val coords = arrayOf(
                MotionEvent.PointerCoords().apply { x = x0; y = y0; pressure = 1f; size = 1f },
                MotionEvent.PointerCoords().apply { x = x1; y = y1; pressure = 1f; size = 1f }
            )
            return MotionEvent.obtain(t, t + dt, action, 2, pProps, coords, 0, 0, 1f, 1f, 0, 0, 0, 0)
        }

        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 540f, 300f, 0)))
        val pointerDown = twoFingerEvent(
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
            20, 540f, 300f, 660f, 300f
        )
        assertTrue(container.onInterceptTouchEvent(pointerDown))

        // Spread fingers outward across several frames from 120px span to 360px span
        container.onTouchEvent(twoFingerEvent(MotionEvent.ACTION_MOVE, 50, 500f, 300f, 700f, 300f))
        container.onTouchEvent(twoFingerEvent(MotionEvent.ACTION_MOVE, 80, 440f, 300f, 760f, 300f))
        container.onTouchEvent(twoFingerEvent(MotionEvent.ACTION_MOVE, 110, 400f, 300f, 800f, 300f))
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue("Expected scale > 1.0 after pinch spread, was ${zoomController.scale}", zoomController.scale > 1.15f)
        assertTrue(zoomBinding.tvZoomStatusBadge.isVisible)
        assertFalse(applied.isEmpty())
    }

    @Test
    fun `closing mini player via close button or swipe cancels to HIDDEN without reverting card to portrait expanded layout`() {
        val activityController = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_TubeLite)
        val mainBinding = ActivityMainBinding.inflate(LayoutInflater.from(activity))
        activity.setContentView(mainBinding.root)
        mainBinding.rootContainer.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        mainBinding.rootContainer.layout(0, 0, 1080, 1920)

        val states = mutableListOf<WatchPlayerState>()
        val repo = (ApplicationProvider.getApplicationContext<TubeLiteApp>()).repository
        val controller = WatchMiniPlayerController(
            activity = activity,
            rootContainer = mainBinding.rootContainer,
            navDivider = mainBinding.navDivider,
            binding = mainBinding.miniPlayer,
            adBlockEngine = AdBlockEngine(isEnabled = true),
            repository = repo,
            userAgent = "TestUA",
            isDarkMode = { true },
            subscribedKeysProvider = { emptyList() },
            host = object : WatchMiniPlayerController.Host {
                override fun onWatchStateChanged(state: WatchPlayerState, videoUrl: String, isPlaying: Boolean) {
                    states.add(state)
                }
                override fun onWatchOpenBrowseUrl(url: String) = Unit
                override fun onWatchShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) = Unit
                override fun onWatchHideCustomView() = Unit
                override fun onWatchShareRequested(url: String, title: String) = Unit
                override fun onWatchDownloadRequested(url: String, title: String, channelName: String) = Unit
                override fun onWatchSaveRequested(url: String, title: String, channelName: String) = Unit
                override fun onWatchSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) = Unit
                override fun onWatchAdSkipped() = Unit
                override fun onWatchVideoMetaUpdated(url: String, title: String, channelName: String) = Unit
                override fun onWatchPlaybackProgress(url: String, positionSec: Int, durationSec: Int) = Unit
                override fun onWatchRendererRecovered() = Unit
                override fun onWatchProgressBarChanged(progress: Int) = Unit
                override fun isFullscreenActive(): Boolean = false
                override fun isLandscapeWatchActive(): Boolean = false
            }
        )
        controller.setup()

        controller.openVideo("https://m.youtube.com/watch?v=dQw4w9WgXcQ", startExpanded = false)
        assertEquals(WatchPlayerState.MINI, controller.state)
        assertTrue(mainBinding.miniPlayer.miniPlayerCard.isVisible)

        val miniLp = mainBinding.miniPlayer.miniPlayerCard.layoutParams as ConstraintLayout.LayoutParams
        val miniWBeforeClose = miniLp.width
        val miniHBeforeClose = miniLp.height
        assertTrue(miniWBeforeClose > 0 && miniHBeforeClose > 0)

        // Tap card to show controls, then click Close
        val t = SystemClock.uptimeMillis()
        mainBinding.miniPlayer.miniTouchOverlay.dispatchTouchEvent(
            MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
        )
        mainBinding.miniPlayer.miniTouchOverlay.dispatchTouchEvent(
            MotionEvent.obtain(t, t + 30, MotionEvent.ACTION_UP, 50f, 50f, 0)
        )
        assertTrue(mainBinding.miniPlayer.miniControlsOverlay.isVisible)

        mainBinding.miniPlayer.btnMiniClose.performClick()
        assertEquals(WatchPlayerState.HIDDEN, controller.state)
        assertEquals(WatchPlayerState.HIDDEN, states.last())
        assertFalse(mainBinding.miniPlayer.miniTouchOverlay.isVisible)
        assertFalse(mainBinding.miniPlayer.miniControlsOverlay.isVisible)

        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350))
        assertFalse(mainBinding.miniPlayer.miniPlayerCard.isVisible)
        assertEquals(WatchPlayerState.HIDDEN, controller.state)
        // Must stay at floating card size rather than expanding back to 0x0 portrait fullscreen
        val lpAfterClose = mainBinding.miniPlayer.miniPlayerCard.layoutParams as ConstraintLayout.LayoutParams
        assertEquals(miniWBeforeClose, lpAfterClose.width)
        assertEquals(miniHBeforeClose, lpAfterClose.height)
        controller.destroy()
        activityController.pause().stop().destroy()
    }

    @Test
    fun `cancelling System PiP exits to onStop and closes Watch instead of restoring portrait expanded`() {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val mainActivity = activityController.get()

        val watchControllerField = MainActivity::class.java.getDeclaredField("watchMiniPlayerController").apply {
            isAccessible = true
        }
        val watchController = watchControllerField.get(mainActivity) as WatchMiniPlayerController
        watchController.openVideo("https://m.youtube.com/watch?v=dQw4w9WgXcQ", startExpanded = true)
        assertEquals(WatchPlayerState.EXPANDED, watchController.state)

        // Enter PiP
        activityController.pause()
        mainActivity.onPictureInPictureModeChanged(true, Configuration(mainActivity.resources.configuration))
        assertEquals(WatchPlayerState.PIP, watchController.state)

        // Simulate Android closing System PiP (onPictureInPictureModeChanged(false) while STARTED -> onStop())
        mainActivity.onPictureInPictureModeChanged(false, Configuration(mainActivity.resources.configuration))
        activityController.stop()

        assertEquals(WatchPlayerState.HIDDEN, watchController.state)
        assertFalse(mainActivity.findViewById<View>(R.id.miniPlayer).isVisible)

        // Now verify restoring System PiP (-> onStart -> onResume) restores EXPANDED cleanly
        activityController.start().resume()
        watchController.openVideo("https://m.youtube.com/watch?v=dQw4w9WgXcQ", startExpanded = true)
        activityController.pause()
        mainActivity.onPictureInPictureModeChanged(true, Configuration(mainActivity.resources.configuration))
        assertEquals(WatchPlayerState.PIP, watchController.state)

        mainActivity.onPictureInPictureModeChanged(false, Configuration(mainActivity.resources.configuration))
        activityController.resume()
        assertEquals(WatchPlayerState.EXPANDED, watchController.state)
        activityController.pause().stop().destroy()
    }

    @Test
    fun `swiping mini player past dismiss threshold closes to HIDDEN even if touched mid-slide`() {
        val activityController = Robolectric.buildActivity(AppCompatActivity::class.java).setup()
        val activity = activityController.get()
        activity.setTheme(R.style.Theme_TubeLite)
        val mainBinding = ActivityMainBinding.inflate(LayoutInflater.from(activity))
        activity.setContentView(mainBinding.root)
        mainBinding.rootContainer.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        mainBinding.rootContainer.layout(0, 0, 1080, 1920)
        mainBinding.navDivider.layout(0, 1760, 1080, 1762)

        val repo = (ApplicationProvider.getApplicationContext<TubeLiteApp>()).repository
        val controller = WatchMiniPlayerController(
            activity = activity,
            rootContainer = mainBinding.rootContainer,
            navDivider = mainBinding.navDivider,
            binding = mainBinding.miniPlayer,
            adBlockEngine = AdBlockEngine(isEnabled = true),
            repository = repo,
            userAgent = "TestUA",
            isDarkMode = { true },
            subscribedKeysProvider = { emptyList() },
            host = object : WatchMiniPlayerController.Host {
                override fun onWatchStateChanged(state: WatchPlayerState, videoUrl: String, isPlaying: Boolean) = Unit
                override fun onWatchOpenBrowseUrl(url: String) = Unit
                override fun onWatchShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) = Unit
                override fun onWatchHideCustomView() = Unit
                override fun onWatchShareRequested(url: String, title: String) = Unit
                override fun onWatchDownloadRequested(url: String, title: String, channelName: String) = Unit
                override fun onWatchSaveRequested(url: String, title: String, channelName: String) = Unit
                override fun onWatchSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) = Unit
                override fun onWatchAdSkipped() = Unit
                override fun onWatchVideoMetaUpdated(url: String, title: String, channelName: String) = Unit
                override fun onWatchPlaybackProgress(url: String, positionSec: Int, durationSec: Int) = Unit
                override fun onWatchRendererRecovered() = Unit
                override fun onWatchProgressBarChanged(progress: Int) = Unit
                override fun isFullscreenActive(): Boolean = false
                override fun isLandscapeWatchActive(): Boolean = false
            }
        )
        controller.setup()
        controller.openVideo("https://m.youtube.com/watch?v=dQw4w9WgXcQ", startExpanded = false)
        assertEquals(WatchPlayerState.MINI, controller.state)

        mainBinding.rootContainer.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        mainBinding.rootContainer.layout(0, 0, 1080, 1920)

        val t = SystemClock.uptimeMillis()
        mainBinding.miniPlayer.miniTouchOverlay.dispatchTouchEvent(
            MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 900f, 1500f, 0)
        )
        mainBinding.miniPlayer.miniTouchOverlay.dispatchTouchEvent(
            MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_MOVE, 1300f, 1500f, 0)
        )
        mainBinding.miniPlayer.miniTouchOverlay.dispatchTouchEvent(
            MotionEvent.obtain(t, t + 80, MotionEvent.ACTION_UP, 1300f, 1500f, 0)
        )
        // Stray touch mid-dismiss animation must NOT abort cancellation
        mainBinding.miniPlayer.miniTouchOverlay.dispatchTouchEvent(
            MotionEvent.obtain(t + 100, t + 100, MotionEvent.ACTION_DOWN, 950f, 1500f, 0)
        )
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400))

        assertEquals(WatchPlayerState.HIDDEN, controller.state)
        assertFalse(mainBinding.miniPlayer.miniPlayerCard.isVisible)
        controller.destroy()
        activityController.pause().stop().destroy()
    }

    @Test
    fun `zoomable layout fires onZoomSurfaceTouched on single tap in landscape but suppresses it after two-finger pinch`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = true
            landscapeGesturesEnabled = true
            seekGestureEnabled = true
        }
        container.addView(FrameLayout(activity), FrameLayout.LayoutParams(1200, 600))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1200, 600)

        var surfaceTouches = 0
        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() { surfaceTouches++ }
            override fun onPinchScale(scaleFactor: Float) = Unit
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) = Unit
            override fun onGestureEnd() = Unit
        }

        val t = SystemClock.uptimeMillis()
        // 1. Single tap -> triggers onZoomSurfaceTouched() once on ACTION_UP
        container.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 600f, 300f, 0))
        container.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, 604f, 302f, 0))
        assertEquals(1, surfaceTouches)

        // 2. Multi-finger pinch followed by final single-finger ACTION_UP -> must NOT emit extra tap toggle
        val pProps = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply { x = 520f; y = 300f; pressure = 1f; size = 1f },
            MotionEvent.PointerCoords().apply { x = 680f; y = 300f; pressure = 1f; size = 1f }
        )
        container.dispatchTouchEvent(MotionEvent.obtain(t + 200, t + 200, MotionEvent.ACTION_DOWN, 520f, 300f, 0))
        container.dispatchTouchEvent(
            MotionEvent.obtain(
                t + 200,
                t + 220,
                MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2,
                pProps,
                coords,
                0, 0, 1f, 1f, 0, 0, 0, 0
            )
        )
        container.dispatchTouchEvent(
            MotionEvent.obtain(
                t + 200,
                t + 250,
                MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                2,
                pProps,
                coords,
                0, 0, 1f, 1f, 0, 0, 0, 0
            )
        )
        val countBeforeFinalUp = surfaceTouches
        container.dispatchTouchEvent(MotionEvent.obtain(t + 200, t + 280, MotionEvent.ACTION_UP, 520f, 300f, 0))
        assertEquals(countBeforeFinalUp, surfaceTouches)
    }

    @Test
    fun `entering fullscreen or landscape watch automatically reveals btnLandscapeLock and locks screen on click`() {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val mainActivity = activityController.get()

        val watchControllerField = MainActivity::class.java.getDeclaredField("watchMiniPlayerController").apply {
            isAccessible = true
        }
        val watchController = watchControllerField.get(mainActivity) as WatchMiniPlayerController
        val lockControllerField = MainActivity::class.java.getDeclaredField("landscapeLockController").apply {
            isAccessible = true
        }
        val lockController = lockControllerField.get(mainActivity) as LandscapeLockController
        val lockButton = mainActivity.findViewById<ImageButton>(R.id.btnLandscapeLock)
        val lockShield = mainActivity.findViewById<View>(R.id.landscapeLockShield)

        assertFalse(lockButton.isVisible)
        assertFalse(lockShield.isVisible)

        watchController.openVideo("https://m.youtube.com/watch?v=dQw4w9WgXcQ", startExpanded = true)
        mainActivity.onWatchShowCustomView(FrameLayout(mainActivity), WebChromeClient.CustomViewCallback { })
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(lockController.isAvailable)
        assertTrue(lockButton.isVisible)

        // Tap lock button -> locks screen and shows touch shield
        lockButton.performClick()
        assertTrue(lockController.isLocked)
        assertTrue(lockShield.isVisible)

        // Exit fullscreen -> unlocks and hides both lock button and shield
        mainActivity.onWatchHideCustomView()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(lockController.isAvailable)
        assertFalse(lockController.isLocked)
        assertFalse(lockButton.isVisible)
        assertFalse(lockShield.isVisible)
        activityController.pause().stop().destroy()
    }

    @Test
    fun `zoomable layout never hijacks bottom time slider drags in portrait or landscape and yields on scrubber touch lock`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        var currentScale = 1.65f
        var seekStarts = 0
        var panCalls = 0
        var minimizeStarts = 0

        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = true
            landscapeGesturesEnabled = true
            seekGestureEnabled = true
            portraitMinimizeEnabled = true
            currentScaleProvider = { currentScale }
            fillScaleProvider = { 1.30f }
            listener = object : ZoomableFrameLayout.Listener {
                override fun onZoomSurfaceTouched() = Unit
                override fun onPinchScale(scaleFactor: Float) = Unit
                override fun onPanBy(deltaNormX: Float, deltaNormY: Float) { panCalls++ }
                override fun onGestureEnd() = Unit
                override fun onSeekGestureStart() { seekStarts++ }
                override fun onPortraitMinimizeStart() { minimizeStarts++ }
            }
        }
        container.addView(FrameLayout(activity), FrameLayout.LayoutParams(1200, 500))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1200, 500)

        val t = SystemClock.uptimeMillis()
        // Landscape bottom scrubber zone (y = 410 = 0.82 * h): must pass through even with zoom > fill
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 300f, 410f, 0)))
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_MOVE, 650f, 412f, 0)))
        container.onInterceptTouchEvent(MotionEvent.obtain(t, t + 80, MotionEvent.ACTION_UP, 650f, 412f, 0))
        assertEquals(0, panCalls)
        assertEquals(0, seekStarts)

        // With childScrubberTouchActive = true from WebBridge, even mid-height horizontal drag passes through
        currentScale = 1.0f
        container.onInterceptTouchEvent(MotionEvent.obtain(t + 200, t + 200, MotionEvent.ACTION_DOWN, 300f, 260f, 0))
        container.setChildScrubberTouchActive(true)
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t + 200, t + 240, MotionEvent.ACTION_MOVE, 650f, 262f, 0)))
        assertEquals(0, seekStarts)

        // Portrait expanded mode (1080x1920): bottom scrubber region (~80% of 16:9 height = 490px) passes through
        container.landscapeGesturesEnabled = false
        container.zoomEnabled = false
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1080, 1920)
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t + 400, t + 400, MotionEvent.ACTION_DOWN, 220f, 490f, 0)))
        assertFalse(container.onInterceptTouchEvent(MotionEvent.obtain(t + 400, t + 450, MotionEvent.ACTION_MOVE, 620f, 495f, 0)))
        assertEquals(0, seekStarts)
        assertEquals(0, minimizeStarts)
    }

    @Test
    fun `landscape gesture controller clamps swipe seek strictly below video EOF`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val inflater = LayoutInflater.from(activity)
        val controller = LandscapeGestureController(
            context = activity,
            window = activity.window,
            brightnessBinding = LayoutVerticalGestureMeterBinding.inflate(inflater),
            volumeBinding = LayoutVerticalGestureMeterBinding.inflate(inflater),
            seekPreviewPill = null
        )

        val sid = controller.beginSeekGesture(cachedSec = 95, cachedDurationSec = 100, anchorIsLive = true)
        controller.updateSeekAnchor(sid, liveCurrentSec = 95, liveDurationSec = 100)
        val target = controller.adjustSeekBy(totalDxNorm = 0.90f)!!
        assertTrue("Expected swipe seek ($target) to stop strictly before duration 100s", target <= 98)
        assertEquals(target, controller.finishSeekGesture(commit = true))
    }

    @Test
    fun `landscape lock syncs with controls in unlock mode, shows lock-only on locked tap, and stays synced after unlock`() {
        val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val mainActivity = activityController.get()

        val watchControllerField = MainActivity::class.java.getDeclaredField("watchMiniPlayerController").apply {
            isAccessible = true
        }
        val watchController = watchControllerField.get(mainActivity) as WatchMiniPlayerController
        val lockControllerField = MainActivity::class.java.getDeclaredField("landscapeLockController").apply {
            isAccessible = true
        }
        val lockController = lockControllerField.get(mainActivity) as LandscapeLockController
        val lockButton = mainActivity.findViewById<ImageButton>(R.id.btnLandscapeLock)
        val lockShield = mainActivity.findViewById<View>(R.id.landscapeLockShield)

        watchController.openVideo("https://m.youtube.com/watch?v=dQw4w9WgXcQ", startExpanded = true)
        mainActivity.onWatchSimulatedFullscreenChanged(true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(lockController.isAvailable)
        assertTrue(lockButton.isVisible)

        // Unlock mode: stays open while controls stay visible (even beyond 3.5s)
        mainActivity.onWatchPlayerControlsVisibilityChanged(true)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(4200))
        assertTrue(lockController.isButtonShowing)
        assertTrue(lockButton.isVisible)

        // Controls hide on tap/autohide -> lock button hides together with them
        mainActivity.onWatchPlayerControlsVisibilityChanged(false)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350))
        assertFalse(lockController.isButtonShowing)
        assertFalse(lockButton.isVisible)

        // Controls reappear on tap -> lock button reappears together with them
        mainActivity.onWatchPlayerControlsVisibilityChanged(true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(lockController.isButtonShowing)
        assertTrue(lockButton.isVisible)

        // Lock screen -> shield active, lock confirmation auto-hides leaving pure video
        lockButton.performClick()
        assertTrue(lockController.isLocked)
        assertTrue(lockShield.isVisible)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(2100))
        assertFalse(lockButton.isVisible)

        // Lock mode: controls reports are ignored; tapping shield reveals ONLY lock button
        mainActivity.onWatchPlayerControlsVisibilityChanged(true)
        assertFalse(lockButton.isVisible)
        lockShield.performClick()
        assertTrue(lockButton.isVisible)

        // Unlock tap -> unlocks immediately, hides shield, and keeps lock button shown with woken controls
        lockButton.performClick()
        assertFalse(lockController.isLocked)
        assertFalse(lockShield.isVisible)
        assertTrue(lockController.isButtonShowing)
        assertTrue(lockButton.isVisible)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(4200))
        assertTrue(lockButton.isVisible)

        // Tapping video after unlock hides woken controls & lock button together
        mainActivity.onWatchPlayerControlsVisibilityChanged(false)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(350))
        assertFalse(lockButton.isVisible)
        activityController.pause().stop().destroy()
    }

    @Test
    fun `offline download lifecycle persists progress, recognizes playable local MP4, and launches OfflinePlayerActivity`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as TubeLiteApp
        val videoId = "abc123XYZ89"
        val watchUrl = "https://m.youtube.com/watch?v=$videoId"
        val tempFile = java.io.File(app.downloadManager.offlineVideosDir, "video_$videoId.mp4")
        tempFile.writeBytes(ByteArray(4096) { 0x2A })

        kotlinx.coroutines.runBlocking {
            app.repository.addToDownloads(
                url = watchUrl,
                title = "Offline Test Clip",
                channelName = "Test Channel",
                quality = "720p",
                status = com.example.data.local.VideoEntity.DOWNLOAD_STATUS_DOWNLOADING
            )
            app.repository.updateDownloadProgress(
                videoId = videoId,
                status = com.example.data.local.VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
                progress = 54,
                downloadedBytes = 2048L,
                totalBytes = 4096L
            )
            val downloading = app.repository.getVideoById(videoId)!!
            assertTrue(downloading.isActivelyDownloading())
            assertFalse(downloading.hasPlayableOfflineFile())
            assertEquals(54, downloading.downloadProgress)

            app.repository.updateDownloadCompleted(
                videoId = videoId,
                fileBytes = tempFile.length(),
                localFilePath = tempFile.absolutePath
            )
            val completed = app.repository.getVideoById(videoId)!!
            assertTrue(completed.hasPlayableOfflineFile())
            assertFalse(completed.isActivelyDownloading())
            assertEquals(100, completed.downloadProgress)

            val playerController = Robolectric.buildActivity(
                com.example.ui.player.OfflinePlayerActivity::class.java,
                com.example.ui.player.OfflinePlayerActivity.createIntent(context, videoId)
            ).setup()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val playerActivity = playerController.get()
            val titleView = playerActivity.findViewById<android.widget.TextView>(R.id.tvVideoTitle)
            assertEquals("Offline Test Clip", titleView.text.toString())
            playerController.pause().stop().destroy()

            val audioFile = java.io.File(app.downloadManager.offlineVideosDir, "video_$videoId.audio.m4a")
            audioFile.writeBytes(ByteArray(2048) { 0x1B })
            assertEquals(audioFile, com.example.download.VideoDownloadManager.findCompanionAudioFile(tempFile))

            app.repository.removeFromTab(videoId, com.example.data.repository.LibraryTab.DOWNLOADS)
            assertFalse(tempFile.exists())
            assertFalse(audioFile.exists())
        }
    }

    @Test
    fun `tapping Downloads items opens active video, resumes paused or failed downloads, and plays completed offline files`() {
        val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val mainActivity = mainController.get()
        val app = mainActivity.application as TubeLiteApp
        val openedUrls = mutableListOf<String>()

        val libraryFragment = com.example.ui.library.LibraryFragment()
        mainActivity.supportFragmentManager.beginTransaction()
            .replace(R.id.libraryContainer, libraryFragment, com.example.ui.library.LibraryFragment.TAG)
            .commitNow()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val hostField = com.example.ui.library.LibraryFragment::class.java.getDeclaredField("host").apply {
            isAccessible = true
        }
        hostField.set(libraryFragment, object : com.example.ui.library.LibraryFragment.Host {
            override fun onOpenVideoFromLibrary(url: String) { openedUrls.add(url) }
            override fun onOpenInYoutubeFromLibrary(url: String) = Unit
            override fun onShareVideoFromLibrary(url: String, title: String) = Unit
            override fun onAdBlockSettingChanged(enabled: Boolean) = Unit
            override fun onResetAdBlockCounter() = Unit
            override fun onOpenSettings() = Unit
        })

        libraryFragment.selectTab(com.example.data.repository.LibraryTab.DOWNLOADS)
        val clickMethod = com.example.ui.library.LibraryFragment::class.java.getDeclaredMethod(
            "handleVideoItemClick",
            com.example.data.local.VideoEntity::class.java
        ).apply { isAccessible = true }

        // 1. Active download -> opens video (tap-to-pause remains disabled)
        val activeItem = com.example.data.local.VideoEntity(
            videoId = "vid_active_1",
            url = "https://m.youtube.com/watch?v=vid_active_1",
            title = "Active Download Video",
            channelName = "Channel",
            thumbnailUrl = "",
            isDownload = true,
            downloadQuality = "720p",
            downloadStatus = com.example.data.local.VideoEntity.DOWNLOAD_STATUS_DOWNLOADING,
            downloadProgress = 42
        )
        clickMethod.invoke(libraryFragment, activeItem)
        assertEquals(listOf("https://m.youtube.com/watch?v=vid_active_1"), openedUrls)

        // 2. Paused download -> resumes download instead of opening online player
        val pausedItem = activeItem.copy(
            videoId = "vid_paused_1",
            url = "https://m.youtube.com/watch?v=vid_paused_1",
            downloadStatus = com.example.data.local.VideoEntity.DOWNLOAD_STATUS_PAUSED,
            downloadProgress = 35
        )
        clickMethod.invoke(libraryFragment, pausedItem)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("https://m.youtube.com/watch?v=vid_active_1"), openedUrls)
        val startedServiceAfterPaused = Shadows.shadowOf(mainActivity).nextStartedService
        assertEquals(
            com.example.download.VideoDownloadService::class.java.name,
            startedServiceAfterPaused?.component?.className
        )

        // 3. Failed download -> retries download instead of opening online player
        val failedItem = activeItem.copy(
            videoId = "vid_failed_1",
            url = "https://m.youtube.com/watch?v=vid_failed_1",
            downloadStatus = com.example.data.local.VideoEntity.DOWNLOAD_STATUS_FAILED,
            downloadError = "HTTP 403"
        )
        clickMethod.invoke(libraryFragment, failedItem)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf("https://m.youtube.com/watch?v=vid_active_1"), openedUrls)
        val startedServiceAfterFailed = Shadows.shadowOf(mainActivity).nextStartedService
        assertEquals(
            com.example.download.VideoDownloadService::class.java.name,
            startedServiceAfterFailed?.component?.className
        )

        // 4. Completed offline file -> launches OfflinePlayerActivity
        val offlineFile = java.io.File(app.downloadManager.offlineVideosDir, "video_vid_done_1.mp4")
        offlineFile.writeBytes(ByteArray(2048) { 0x11 })
        val completedItem = activeItem.copy(
            videoId = "vid_done_1",
            url = "https://m.youtube.com/watch?v=vid_done_1",
            downloadStatus = com.example.data.local.VideoEntity.DOWNLOAD_STATUS_COMPLETED,
            downloadProgress = 100,
            localFilePath = offlineFile.absolutePath
        )
        clickMethod.invoke(libraryFragment, completedItem)
        val startedOfflineIntent = Shadows.shadowOf(mainActivity).nextStartedActivity
        assertEquals(
            com.example.ui.player.OfflinePlayerActivity::class.java.name,
            startedOfflineIntent?.component?.className
        )
        offlineFile.delete()
        mainController.pause().stop().destroy()
    }

    @Test
    fun `landscape gesture controller uses controlled symmetric seek sweep forward and backward`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val inflater = LayoutInflater.from(activity)
        val controller = LandscapeGestureController(
            context = activity,
            window = activity.window,
            brightnessBinding = LayoutVerticalGestureMeterBinding.inflate(inflater),
            volumeBinding = LayoutVerticalGestureMeterBinding.inflate(inflater),
            seekPreviewPill = android.widget.TextView(activity).apply { visibility = View.GONE }
        )

        val sid = controller.beginSeekGesture(cachedSec = 200, cachedDurationSec = 600, anchorIsLive = true)
        controller.updateSeekAnchor(sid, liveCurrentSec = 200, liveDurationSec = 600)

        // Half-screen drag forward stays fine-grained (<= 25s on a 10m video)
        val forwardTarget = controller.adjustSeekBy(totalDxNorm = 0.50f)!!
        assertTrue("Expected controlled forward target ($forwardTarget) in 205..225", forwardTarget in 205..225)

        // Reversing backward past start in the same drag smoothly rewinds below anchor
        val backwardTarget = controller.adjustSeekBy(totalDxNorm = -0.50f)!!
        assertTrue("Expected symmetric backward target ($backwardTarget) in 175..195", backwardTarget in 175..195)
        assertEquals(backwardTarget, controller.finishSeekGesture(commit = true))
    }

    @Test
    fun `zoom controller toggleOriginalAndFill toggles between original and fill and syncs callback`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val zoomBinding = LayoutLandscapeZoomHudBinding.inflate(LayoutInflater.from(activity))
        val stateCallbacks = mutableListOf<Pair<Float, Boolean>>()
        val controller = LandscapeZoomController(
            binding = zoomBinding,
            onApplyZoomToWeb = { _, _, _, _ -> },
            onQueryFillScale = { cb -> cb(1.32f) },
            onZoomStateChanged = { scale, filledOrMore -> stateCallbacks.add(scale to filledOrMore) }
        )
        controller.setup()
        controller.activate(showHudImmediately = false)

        assertTrue(controller.toggleOriginalAndFill())
        assertEquals(1.32f, controller.scale, 0.01f)
        assertTrue(stateCallbacks.last().second)

        assertFalse(controller.toggleOriginalAndFill())
        assertEquals(1.0f, controller.scale, 0.01f)
        assertFalse(stateCallbacks.last().second)
    }

    @Test
    fun `offline player hosts online-parity zoom container, brightness and volume meters, and seek pill`() {
        val offlineController = Robolectric.buildActivity(
            com.example.ui.player.OfflinePlayerActivity::class.java,
            com.example.ui.player.OfflinePlayerActivity.createIntent(
                androidx.test.core.app.ApplicationProvider.getApplicationContext(),
                "non_existent_id"
            )
        ).setup()
        val activity = offlineController.get()

        assertTrue(activity.findViewById<View>(R.id.offlineZoomContainer) is ZoomableFrameLayout)
        assertTrue(activity.findViewById<View>(R.id.brightnessVerticalHud) != null)
        assertTrue(activity.findViewById<View>(R.id.volumeVerticalHud) != null)
        assertTrue(activity.findViewById<View>(R.id.offlineZoomHud) != null)
        assertTrue(activity.findViewById<View>(R.id.tvSeekPreviewPill) != null)

        offlineController.pause().stop().destroy()
    }

    @Test
    fun `offline player applies display cutout margins to zoom container so video stays below punch hole`() {
        val offlineController = Robolectric.buildActivity(
            com.example.ui.player.OfflinePlayerActivity::class.java,
            com.example.ui.player.OfflinePlayerActivity.createIntent(
                ApplicationProvider.getApplicationContext(),
                "cutout_test_id"
            )
        ).setup()
        val activity = offlineController.get()
        val root = activity.findViewById<View>(R.id.offlinePlayerRoot)
        val zoomContainer = activity.findViewById<View>(R.id.offlineZoomContainer)

        val simulatedInsets = androidx.core.view.WindowInsetsCompat.Builder()
            .setInsets(
                androidx.core.view.WindowInsetsCompat.Type.displayCutout(),
                androidx.core.graphics.Insets.of(48, 84, 0, 0)
            )
            .setInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars(),
                androidx.core.graphics.Insets.of(0, 84, 0, 32)
            )
            .build()

        androidx.core.view.ViewCompat.dispatchApplyWindowInsets(root, simulatedInsets)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val lp = zoomContainer.layoutParams as android.view.ViewGroup.MarginLayoutParams
        assertEquals(48, lp.leftMargin)
        assertEquals(84, lp.topMargin)
        assertEquals(0, lp.rightMargin)
        assertEquals(0, lp.bottomMargin)

        offlineController.pause().stop().destroy()
    }

    @Test
    fun `download manager allows immediate retry without prior cancel and service helper is crash safe`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as TubeLiteApp
        val testUrl = "https://m.youtube.com/watch?v=retryTest999"

        // Calling enqueueDownload repeatedly without cancelDownload must cleanly increment generation without throwing
        app.downloadManager.enqueueDownload(
            url = testUrl,
            title = "Retry Test Video",
            channelName = "Channel",
            quality = "720p"
        )
        app.downloadManager.enqueueDownload(
            url = testUrl,
            title = "Retry Test Video",
            channelName = "Channel",
            quality = "360p"
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        // Starting the download foreground service helper should succeed safely
        com.example.download.VideoDownloadService.ensureServiceRunning(context, "Retry Test Video")
        val startedIntent = Shadows.shadowOf(app).nextStartedService
        assertEquals(
            com.example.download.VideoDownloadService::class.java.name,
            startedIntent?.component?.className
        )

        app.downloadManager.cancelDownload("retryTest999")
    }

    @Test
    fun `not interested profile records video, channel, and topic signals and supports undo`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val app = context.applicationContext as TubeLiteApp

        val snapshot = app.repository.markNotInterested(
            url = "https://m.youtube.com/watch?v=notIntTest1",
            title = "Best Fake Prank Video 2026 in Hindi",
            channelName = "Clickbait Studio",
            channelUrl = "https://m.youtube.com/@clickbaitstudio"
        )!!

        val updated = app.repository.notInterestedProfileFlow.value
        assertTrue(updated.videoIds.contains("notIntTest1"))
        assertEquals(1, updated.channelWeights["/@clickbaitstudio"])
        assertEquals(1, updated.topicWeights["fake"])
        assertEquals(1, updated.topicWeights["prank"])
        assertFalse(updated.topicWeights.containsKey("best"))
        assertFalse(updated.topicWeights.containsKey("video"))

        // Undo reverts profile back to previous state
        app.repository.restoreNotInterestedSnapshot(snapshot)
        val reverted = app.repository.notInterestedProfileFlow.value
        assertFalse(reverted.videoIds.contains("notIntTest1"))
        assertFalse(reverted.channelWeights.containsKey("/@clickbaitstudio"))
    }

    @Test
    fun `web bridge forwards not interested selection to listener on main looper`() {
        var receivedUrl = ""
        var receivedTitle = ""
        var receivedChannel = ""
        var receivedChannelUrl = ""
        val bridge = com.example.web.WebBridge(object : com.example.web.WebBridge.BridgeListener {
            override fun onPlaybackStateChanged(isPlaying: Boolean) = Unit
            override fun onVideoMetaUpdated(url: String, title: String, channelName: String) = Unit
            override fun onRouteChanged(url: String) = Unit
            override fun onSwipeRefreshAllowedChanged(allowed: Boolean) = Unit
            override fun onAdSkipped() = Unit
            override fun onShareRequested(url: String, title: String) = Unit
            override fun onDownloadRequested(url: String, title: String, channelName: String) = Unit
            override fun onSaveRequested(url: String, title: String, channelName: String) = Unit
            override fun onSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) = Unit
            override fun onPlaybackProgress(url: String, positionSec: Int, durationSec: Int) = Unit
            override fun onNotInterestedRequested(
                url: String,
                title: String,
                channelName: String,
                channelUrl: String
            ) {
                receivedUrl = url
                receivedTitle = title
                receivedChannel = channelName
                receivedChannelUrl = channelUrl
            }
        })

        bridge.requestNotInterested(
            "https://m.youtube.com/watch?v=bridgeVid99",
            "Gaming Highlights",
            "Gamer Channel",
            "https://m.youtube.com/@gamer"
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals("https://m.youtube.com/watch?v=bridgeVid99", receivedUrl)
        assertEquals("Gaming Highlights", receivedTitle)
        assertEquals("Gamer Channel", receivedChannel)
        assertEquals("https://m.youtube.com/@gamer", receivedChannelUrl)
    }

    @Test
    fun `offline player builds PiP params with controls when playing`() {
        val offlineController = Robolectric.buildActivity(
            com.example.ui.player.OfflinePlayerActivity::class.java,
            com.example.ui.player.OfflinePlayerActivity.createIntent(
                ApplicationProvider.getApplicationContext(),
                "pip_params_test"
            )
        ).setup()
        val activity = offlineController.get()

        val params = activity.buildOfflinePipParams()
        assertTrue(params != null)
        assertFalse(activity.shouldAutoEnterOfflinePip())

        offlineController.pause().stop().destroy()
    }

    @Test
    fun `zoomable layout honors child requestDisallowInterceptTouchEvent in bottom slider zone`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val container = ZoomableFrameLayout(activity).apply {
            zoomEnabled = true
            landscapeGesturesEnabled = true
            seekGestureEnabled = true
        }
        val child = FrameLayout(activity)
        container.addView(child, FrameLayout.LayoutParams(1000, 500))
        container.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        container.layout(0, 0, 1000, 500)

        var seekStarts = 0
        container.listener = object : ZoomableFrameLayout.Listener {
            override fun onZoomSurfaceTouched() = Unit
            override fun onPinchScale(scaleFactor: Float) = Unit
            override fun onPanBy(deltaNormX: Float, deltaNormY: Float) = Unit
            override fun onGestureEnd() = Unit
            override fun onSeekGestureStart() { seekStarts++ }
        }

        // Touch in bottom slider zone (y = 440 out of 500) then child disallows intercept
        val down = MotionEvent.obtain(0L, 0L, MotionEvent.ACTION_DOWN, 300f, 440f, 0)
        container.dispatchTouchEvent(down)
        container.requestDisallowInterceptTouchEvent(true)

        val move = MotionEvent.obtain(0L, 16L, MotionEvent.ACTION_MOVE, 600f, 440f, 0)
        val intercepted = container.onInterceptTouchEvent(move)
        assertFalse("Bottom slider zone must yield to child when child requests disallow", intercepted)
        assertEquals(0, seekStarts)
        down.recycle()
        move.recycle()
    }

    @Test
    fun `web bridge and CardActionBottomSheet expose download and card actions without opening video`() {
        var menuUrl = ""
        var menuTitle = ""
        val bridge = com.example.web.WebBridge(object : com.example.web.WebBridge.BridgeListener {
            override fun onPlaybackStateChanged(isPlaying: Boolean) = Unit
            override fun onVideoMetaUpdated(url: String, title: String, channelName: String) = Unit
            override fun onRouteChanged(url: String) = Unit
            override fun onSwipeRefreshAllowedChanged(allowed: Boolean) = Unit
            override fun onAdSkipped() = Unit
            override fun onShareRequested(url: String, title: String) = Unit
            override fun onDownloadRequested(url: String, title: String, channelName: String) = Unit
            override fun onSaveRequested(url: String, title: String, channelName: String) = Unit
            override fun onSubscribeRequested(channelName: String, channelUrl: String, avatarUrl: String) = Unit
            override fun onPlaybackProgress(url: String, positionSec: Int, durationSec: Int) = Unit
            override fun onOpenCardMenuRequested(
                url: String,
                title: String,
                channelName: String,
                channelUrl: String
            ) {
                menuUrl = url
                menuTitle = title
            }
        })

        bridge.requestOpenCardMenu(
            "https://m.youtube.com/watch?v=cardMenu123",
            "Card Drawer Video",
            "Creator Channel",
            "https://m.youtube.com/@creator"
        )
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("https://m.youtube.com/watch?v=cardMenu123", menuUrl)
        assertEquals("Card Drawer Video", menuTitle)

        val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
        val mainActivity = mainController.get()
        val sheet = com.example.ui.card.CardActionBottomSheet.newInstance(
            url = "https://m.youtube.com/watch?v=cardMenu123",
            title = "Card Drawer Video",
            channelName = "Creator Channel",
            channelUrl = "https://m.youtube.com/@creator"
        )
        sheet.show(mainActivity.supportFragmentManager, com.example.ui.card.CardActionBottomSheet.TAG)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        val rootView = sheet.requireView()
        assertTrue(rootView.findViewById<View>(R.id.rowCardDownload).isVisible)
        rootView.findViewById<View>(R.id.rowCardDownload).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertTrue(
            mainActivity.supportFragmentManager.findFragmentByTag(
                com.example.ui.download.DownloadQualityBottomSheet.TAG
            ) != null
        )
        mainController.pause().stop().destroy()
    }
}
