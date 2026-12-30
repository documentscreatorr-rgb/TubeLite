package com.example

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageButton
import androidx.core.view.isVisible
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows
import com.example.databinding.LayoutLandscapeZoomHudBinding
import com.example.databinding.LayoutVerticalGestureMeterBinding
import com.example.ui.player.LandscapeGestureController
import com.example.ui.player.LandscapeLockController
import com.example.ui.player.LandscapeZoomController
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
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(250))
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
}
