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
 *  - Landscape 2-finger pinch-to-zoom & post-fill zoomed pan gestures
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
    var fillScaleProvider: () -> Float = { 1.25f }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var mode = GestureMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var seekAnchorX = 0f
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var lastGestureY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    private var hadMultiPointer = false
    private var childScrubberTouchActive = false
    private var childRequestedDisallow = false
    private var velocityTracker: VelocityTracker? = null

    fun setChildScrubberTouchActive(active: Boolean) {
        childScrubberTouchActive = active
        if (active && mode != GestureMode.PINCH && mode != GestureMode.NONE) {
            finalizeInterruptedMode()
            recycleVelocityTracker()
        }
    }

    private fun isDownInGestureBand(): Boolean {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        return if (landscapeGesturesEnabled) {
            downY in (h * 0.14f)..(h * 0.58f)
        } else {
            val videoPlayerBandBottom = (w * 0.5625f).coerceAtMost(h * 0.55f)
            downY in (w * 0.05f)..(videoPlayerBandBottom * 0.56f)
        }
    }

    private fun isDownInBottomScrubberZone(): Boolean {
        val w = width.coerceAtLeast(1).toFloat()
        val h = height.coerceAtLeast(1).toFloat()
        return if (landscapeGesturesEnabled) {
            downY >= h * 0.58f
        } else {
            val videoPlayerBandBottom = (w * 0.5625f).coerceAtMost(h * 0.55f)
            val scrubberPad = 48f * resources.displayMetrics.density
            downY in (videoPlayerBandBottom * 0.56f)..(videoPlayerBandBottom + scrubberPad)
        }
    }

    private fun isPanUnlocked(): Boolean {
        return zoomEnabled && currentScaleProvider() > (fillScaleProvider() + PAN_UNLOCK_EPSILON)
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!zoomEnabled) return false
                if (mode != GestureMode.PINCH && mode != GestureMode.NONE) {
                    finalizeInterruptedMode()
                }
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
                if (isPanUnlocked()) {
                    val w = width.coerceAtLeast(1).toFloat()
                    val h = height.coerceAtLeast(1).toFloat()
                    val dx = fx - lastFocusX
                    val dy = fy - lastFocusY
                    if (dx != 0f || dy != 0f) {
                        listener?.onPanBy(dx / w, dy / h)
                    }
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
    ).apply {
        isQuickScaleEnabled = false
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
            isStylusScaleEnabled = false
        }
    }

    override fun requestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {
        childRequestedDisallow = disallowIntercept
        if (disallowIntercept &&
            !childScrubberTouchActive &&
            !isDownInBottomScrubberZone() &&
            isDownInGestureBand() &&
            (zoomEnabled || landscapeGesturesEnabled || portraitMinimizeEnabled || seekGestureEnabled)
        ) {
            return
        }
        super.requestDisallowInterceptTouchEvent(disallowIntercept)
    }

    fun cancelActiveGesture() {
        finalizeInterruptedMode()
        mode = GestureMode.NONE
        recycleVelocityTracker()
    }

    private fun finalizeInterruptedMode() {
        val prevMode = mode
        if (prevMode == GestureMode.NONE) return
        mode = GestureMode.NONE
        when (prevMode) {
            GestureMode.HORIZONTAL_SEEK -> listener?.onSeekGestureEnd(commit = false)
            GestureMode.BRIGHTNESS, GestureMode.VOLUME -> listener?.onMediaGestureEnd()
            GestureMode.PORTRAIT_MINIMIZE -> listener?.onPortraitMinimizeEnd(0f, 0f)
            GestureMode.PAN, GestureMode.PINCH -> listener?.onGestureEnd()
            GestureMode.NONE -> Unit
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            hadMultiPointer = false
            childScrubberTouchActive = false
            childRequestedDisallow = false
        } else if (ev.pointerCount > 1 || ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            hadMultiPointer = true
        }
        val canNotifyTap = zoomEnabled || landscapeGesturesEnabled
        if (canNotifyTap && !hadMultiPointer && !childScrubberTouchActive &&
            !(childRequestedDisallow && !isDownInGestureBand()) &&
            ev.actionMasked == MotionEvent.ACTION_UP && mode == GestureMode.NONE
        ) {
            val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
            val tapSlop = maxOf(touchSlop, (16f * resources.displayMetrics.density).toInt())
            if (dist <= tapSlop) {
                listener?.onZoomSurfaceTouched()
            }
        }
        val res = super.dispatchTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
            childScrubberTouchActive = false
            childRequestedDisallow = false
        }
        return res
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val anyEnabled = zoomEnabled || landscapeGesturesEnabled || portraitMinimizeEnabled || seekGestureEnabled
        if (!anyEnabled) {
            finalizeInterruptedMode()
            recycleVelocityTracker()
            return false
        }

        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            mode = GestureMode.NONE
            childScrubberTouchActive = false
            childRequestedDisallow = false
            downX = ev.x
            downY = ev.y
            lastPanX = ev.x
            lastPanY = ev.y
            lastGestureY = ev.y
        }

        if ((childScrubberTouchActive ||
                (ev.pointerCount == 1 && isDownInBottomScrubberZone()) ||
                (childRequestedDisallow && !isDownInGestureBand())) && ev.pointerCount == 1
        ) {
            finalizeInterruptedMode()
            recycleVelocityTracker()
            return false
        }

        if (zoomEnabled && ev.pointerCount >= 2) {
            parent?.requestDisallowInterceptTouchEvent(true)
            if (mode != GestureMode.PINCH) {
                finalizeInterruptedMode()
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
                if (zoomEnabled) {
                    scaleDetector.onTouchEvent(ev)
                }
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

                // Exclude top chrome bar and bottom YouTube time slider + 48dp scrubber hitbox
                val videoPlayerBandBottom = (w * 0.5625f).coerceAtMost(h * 0.55f)
                val safePortraitBand = (w * 0.05f)..(videoPlayerBandBottom * 0.56f)
                val inSafeLandscapeBand = downY in (h * 0.14f)..(h * 0.58f)

                if (portraitMinimizeEnabled) {
                    if (downY in safePortraitBand && dy > touchSlop * 1.35f && dy > abs(dx) * 1.35f) {
                        mode = GestureMode.PORTRAIT_MINIMIZE
                        listener?.onPortraitMinimizeStart()
                        listener?.onPortraitMinimizeDrag(dy)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }

                // Panning (left/right/up/down) ONLY unlocks once zoomed strictly past Zoom-to-Fill.
                val panUnlocked = isPanUnlocked()
                val isMostlyVertical = abs(dy) > abs(dx) * 1.25f

                if (landscapeGesturesEnabled && inSafeLandscapeBand && isMostlyVertical) {
                    val leftMaxX = if (panUnlocked) w * 0.22f else w * 0.50f
                    val rightMinX = if (panUnlocked) w * 0.78f else w * 0.50f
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

                if (panUnlocked && downY in (h * 0.12f)..(h * 0.60f)) {
                    mode = GestureMode.PAN
                    lastPanX = ev.x
                    lastPanY = ev.y
                    listener?.onZoomSurfaceTouched()
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                val inSeekVerticalBand = if (landscapeGesturesEnabled) {
                    inSafeLandscapeBand
                } else {
                    downY in safePortraitBand
                }
                val edgeGuardPx = (16f * resources.displayMetrics.density).coerceAtMost(w * 0.06f)
                val awayFromEdges = downX in edgeGuardPx..(w - edgeGuardPx)
                val seekSlop = touchSlop * 1.6f
                if (seekGestureEnabled &&
                    !panUnlocked &&
                    inSeekVerticalBand &&
                    awayFromEdges &&
                    abs(dx) > seekSlop &&
                    abs(dx) > abs(dy) * 1.5f
                ) {
                    mode = GestureMode.HORIZONTAL_SEEK
                    seekAnchorX = if (dx >= 0f) downX + seekSlop else downX - seekSlop
                    listener?.onSeekGestureStart()
                    listener?.onSeekGestureDelta((ev.x - seekAnchorX) / w)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                finalizeInterruptedMode()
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
                    if (mode != GestureMode.PINCH && mode != GestureMode.NONE) {
                        finalizeInterruptedMode()
                    }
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
                            val totalDxNorm = (event.x - seekAnchorX) / w
                            listener?.onSeekGestureDelta(totalDxNorm)
                        }
                        GestureMode.PAN -> {
                            val dx = event.x - lastPanX
                            val dy = event.y - lastPanY
                            if (isPanUnlocked() && (dx != 0f || dy != 0f)) {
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
                    listener?.onGestureEnd()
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

    companion object {
        const val PAN_UNLOCK_EPSILON = 0.03f
    }
}
