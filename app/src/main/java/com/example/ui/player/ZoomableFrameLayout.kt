package com.example.ui.player

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Wraps the fullscreen or watch video container.
 * Passes normal taps, scrolling, and bottom-scrubber drags straight through to YouTube, while intercepting:
 *  - Portrait vertical swipe-down on the top 16:9 video region -> smooth interactive minimize morph
 *  - Horizontal left/right swipe across the video body -> live backward/forward seek
 *  - Landscape 2-finger pinch-to-zoom & zoomed pan gestures
 *  - Landscape left-side vertical drag -> Brightness (1-100%)
 *  - Landscape right-side vertical drag -> 200% Volume (0-200%)
 */
class ZoomableFrameLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    interface Listener {
        fun onZoomSurfaceTouched()
        fun onPinchScale(scaleFactor: Float)
        fun onPanBy(deltaNormX: Float, deltaNormY: Float)
        fun onGestureEnd()
        fun onBrightnessGestureStart() {}
        fun onBrightnessGestureDelta(deltaNorm: Float) {}
        fun onVolumeGestureStart() {}
        fun onVolumeGestureDelta(deltaNorm: Float) {}
        fun onMediaGestureEnd() {}
        fun onSeekGestureStart() {}
        fun onSeekGestureDelta(totalDxNorm: Float) {}
        fun onSeekGestureEnd(commit: Boolean) {}
        fun onPortraitMinimizeStart() {}
        fun onPortraitMinimizeDrag(totalDyPx: Float) {}
        fun onPortraitMinimizeEnd(totalDyPx: Float, velocityY: Float) {}
    }

    private enum class GestureMode {
        NONE,
        PINCH,
        PAN,
        BRIGHTNESS,
        VOLUME,
        HORIZONTAL_SEEK,
        PORTRAIT_MINIMIZE
    }

    var listener: Listener? = null
    var zoomEnabled: Boolean = false
    var landscapeGesturesEnabled: Boolean = false
    var portraitMinimizeEnabled: Boolean = false
    var seekGestureEnabled: Boolean = false
    var currentScaleProvider: () -> Float = { 1.0f }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var mode = GestureMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var lastGestureY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var velocityTracker: VelocityTracker? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!zoomEnabled) return false
                mode = GestureMode.PINCH
                listener?.onZoomSurfaceTouched()
                lastFocusX = detector.focusX
                lastFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                if (!zoomEnabled) return false
                val factor = detector.scaleFactor
                if (factor.isFinite() && factor > 0.2f && factor < 5.0f) {
                    listener?.onPinchScale(factor)
                }
                val fx = detector.focusX
                val fy = detector.focusY
                val w = width.coerceAtLeast(1).toFloat()
                val h = height.coerceAtLeast(1).toFloat()
                val dx = fx - lastFocusX
                val dy = fy - lastFocusY
                if (dx != 0f || dy != 0f) {
                    listener?.onPanBy(dx / w, dy / h)
                }
                lastFocusX = fx
                lastFocusY = fy
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                if (mode == GestureMode.PINCH) {
                    mode = GestureMode.NONE
                    listener?.onGestureEnd()
                }
            }
        }
    )

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        if (disallowIntercept &&
            (zoomEnabled || landscapeGesturesEnabled || portraitMinimizeEnabled || seekGestureEnabled)
        ) {
            // Keep parent interception alive so WebView / CustomView cannot block pinch, brightness,
            // volume, portrait minimize, or horizontal seek swipes.
            return
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    fun cancelActiveGesture() {
        mode = GestureMode.NONE
        recycleVelocityTracker()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (zoomEnabled && ev.actionMasked == MotionEvent.ACTION_UP && mode == GestureMode.NONE) {
            val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
            if (dist <= touchSlop) {
                listener?.onZoomSurfaceTouched()
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val anyEnabled = zoomEnabled || landscapeGesturesEnabled || portraitMinimizeEnabled || seekGestureEnabled
        if (!anyEnabled) {
            mode = GestureMode.NONE
            recycleVelocityTracker()
            return false
        }

        if (zoomEnabled && ev.pointerCount >= 2) {
            parent?.requestDisallowInterceptTouchEvent(true)
            if (mode != GestureMode.PINCH) {
                mode = GestureMode.PINCH
                scaleDetector.onTouchEvent(ev)
                val (cx, cy) = computeCentroid(ev)
                lastFocusX = cx
                lastFocusY = cy
            }
            return true
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mode = GestureMode.NONE
                downX = ev.x
                downY = ev.y
                lastPanX = ev.x
                lastPanY = ev.y
                lastGestureY = ev.y
                recycleVelocityTracker()
                if (portraitMinimizeEnabled) {
                    velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                if (mode != GestureMode.NONE) return true
                val w = width.coerceAtLeast(1).toFloat()
                val h = height.coerceAtLeast(1).toFloat()
                val dx = ev.x - downX
                val dy = ev.y - downY
                val dist = hypot(dx.toDouble(), dy.toDouble())
                if (dist <= touchSlop) return false

                val videoPlayerBandBottom = (w * 0.5625f).coerceAtMost(h * 0.55f)
                val safePortraitBand = (w * 0.04f)..(videoPlayerBandBottom * 0.86f)
                val inSafeLandscapeBand = downY in (h * 0.08f)..(h * 0.80f)

                if (portraitMinimizeEnabled) {
                    // Intercept downward swipes inside the 16:9 top video surface (avoid bottom scrubber edge)
                    if (downY in safePortraitBand && dy > touchSlop * 1.35f && dy > abs(dx) * 1.35f) {
                        mode = GestureMode.PORTRAIT_MINIMIZE
                        listener?.onPortraitMinimizeStart()
                        listener?.onPortraitMinimizeDrag(dy)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }

                val zoomedIn = zoomEnabled && currentScaleProvider() > 1.02f
                val isMostlyVertical = abs(dy) > abs(dx) * 1.25f

                if (landscapeGesturesEnabled && inSafeLandscapeBand && isMostlyVertical) {
                    val leftMaxX = if (zoomedIn) w * 0.24f else w * 0.50f
                    val rightMinX = if (zoomedIn) w * 0.76f else w * 0.50f
                    val sweepSpan = (h * 0.58f).coerceAtLeast(1f)
                    when {
                        downX < leftMaxX -> {
                            mode = GestureMode.BRIGHTNESS
                            lastGestureY = ev.y
                            listener?.onBrightnessGestureStart()
                            listener?.onBrightnessGestureDelta((downY - ev.y) / sweepSpan)
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                        downX >= rightMinX -> {
                            mode = GestureMode.VOLUME
                            lastGestureY = ev.y
                            listener?.onVolumeGestureStart()
                            listener?.onVolumeGestureDelta(((downY - ev.y) / sweepSpan) * 2.0f)
                            parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                }

                val inSeekVerticalBand = if (landscapeGesturesEnabled) {
                    inSafeLandscapeBand
                } else {
                    downY in safePortraitBand
                }
                if (seekGestureEnabled &&
                    !zoomedIn &&
                    inSeekVerticalBand &&
                    abs(dx) > touchSlop * 1.25f &&
                    abs(dx) > abs(dy) * 1.45f
                ) {
                    mode = GestureMode.HORIZONTAL_SEEK
                    listener?.onSeekGestureStart()
                    listener?.onSeekGestureDelta(dx / w)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                if (zoomedIn && downY in (h * 0.12f)..(h * 0.78f)) {
                    mode = GestureMode.PAN
                    lastPanX = ev.x
                    lastPanY = ev.y
                    listener?.onZoomSurfaceTouched()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                mode = GestureMode.NONE
                recycleVelocityTracker()
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!zoomEnabled && !landscapeGesturesEnabled && !portraitMinimizeEnabled && !seekGestureEnabled) {
            return super.onTouchEvent(event)
        }

        velocityTracker?.addMovement(event)

        if (zoomEnabled) {
            scaleDetector.onTouchEvent(event)
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastPanX = event.x
                lastPanY = event.y
                lastGestureY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (zoomEnabled) {
                    mode = GestureMode.PINCH
                    val (cx, cy) = computeCentroid(event)
                    lastFocusX = cx
                    lastFocusY = cy
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val w = width.coerceAtLeast(1).toFloat()
                    val h = height.coerceAtLeast(1).toFloat()
                    val sweepSpan = (h * 0.58f).coerceAtLeast(1f)
                    when (mode) {
                        GestureMode.PORTRAIT_MINIMIZE -> {
                            val totalDy = (event.y - downY).coerceAtLeast(0f)
                            listener?.onPortraitMinimizeDrag(totalDy)
                        }
                        GestureMode.BRIGHTNESS -> {
                            val dy = lastGestureY - event.y
                            lastGestureY = event.y
                            if (dy != 0f) {
                                listener?.onBrightnessGestureDelta(dy / sweepSpan)
                            }
                        }
                        GestureMode.VOLUME -> {
                            val dy = lastGestureY - event.y
                            lastGestureY = event.y
                            if (dy != 0f) {
                                listener?.onVolumeGestureDelta((dy / sweepSpan) * 2.0f)
                            }
                        }
                        GestureMode.HORIZONTAL_SEEK -> {
                            val totalDxNorm = (event.x - downX) / w
                            listener?.onSeekGestureDelta(totalDxNorm)
                        }
                        GestureMode.PAN -> {
                            val dx = event.x - lastPanX
                            val dy = event.y - lastPanY
                            if (currentScaleProvider() > 1.02f && (dx != 0f || dy != 0f)) {
                                listener?.onPanBy(dx / w, dy / h)
                            }
                            lastPanX = event.x
                            lastPanY = event.y
                        }
                        else -> Unit
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                var sumX = 0f
                var sumY = 0f
                var count = 0
                for (i in 0 until event.pointerCount) {
                    if (i != upIndex) {
                        sumX += event.getX(i)
                        sumY += event.getY(i)
                        count++
                    }
                }
                if (count > 0) {
                    lastPanX = sumX / count
                    lastPanY = sumY / count
                    lastGestureY = sumY / count
                }
                if (event.pointerCount - 1 < 2 && mode == GestureMode.PINCH) {
                    mode = GestureMode.NONE
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val endedMode = mode
                mode = GestureMode.NONE
                var velY = 0f
                velocityTracker?.let { vt ->
                    vt.computeCurrentVelocity(1000)
                    velY = vt.yVelocity
                }
                recycleVelocityTracker()
                when (endedMode) {
                    GestureMode.PORTRAIT_MINIMIZE -> {
                        val totalDy = (event.y - downY).coerceAtLeast(0f)
                        listener?.onPortraitMinimizeEnd(totalDy, velY)
                    }
                    GestureMode.BRIGHTNESS, GestureMode.VOLUME -> listener?.onMediaGestureEnd()
                    GestureMode.HORIZONTAL_SEEK -> {
                        listener?.onSeekGestureEnd(commit = event.actionMasked == MotionEvent.ACTION_UP)
                    }
                    GestureMode.PAN, GestureMode.PINCH -> listener?.onGestureEnd()
                    GestureMode.NONE -> Unit
                }
            }
        }
        return true
    }

    private fun recycleVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }

    private fun computeCentroid(event: MotionEvent): Pair<Float, Float> {
        var sx = 0f
        var sy = 0f
        val count = event.pointerCount.coerceAtLeast(1)
        for (i in 0 until count) {
            sx += event.getX(i)
            sy += event.getY(i)
        }
        return (sx / count) to (sy / count)
    }
}
