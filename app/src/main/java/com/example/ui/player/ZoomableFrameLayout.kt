package com.example.ui.player

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.hypot

/**
 * Wraps the landscape fullscreen video container or watch WebView.
 * Passes normal single-finger taps and seekbar drags straight through to YouTube,
 * while intercepting 2-finger pinch/pan gestures (and upper-area 1-finger pan when zoomed in).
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
    }

    var listener: Listener? = null
    var zoomEnabled: Boolean = false
    var currentScaleProvider: () -> Float = { 1.0f }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var isGesturing = false
    private var isPinching = false
    private var downX = 0f
    private var downY = 0f
    private var lastPanX = 0f
    private var lastPanY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!zoomEnabled) return false
                isPinching = true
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
                isPinching = false
                listener?.onGestureEnd()
            }
        }
    )

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (zoomEnabled &&
            (ev.actionMasked == MotionEvent.ACTION_DOWN || ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN)
        ) {
            listener?.onZoomSurfaceTouched()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!zoomEnabled) {
            isGesturing = false
            isPinching = false
            return false
        }

        if (ev.pointerCount >= 2) {
            parent?.requestDisallowInterceptTouchEvent(true)
            if (!isGesturing) {
                isGesturing = true
                isPinching = true
                scaleDetector.onTouchEvent(ev)
                val (cx, cy) = computeCentroid(ev)
                lastFocusX = cx
                lastFocusY = cy
            }
            return true
        }

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isGesturing = false
                isPinching = false
                downX = ev.x
                downY = ev.y
                lastPanX = ev.x
                lastPanY = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (isGesturing) return true
                val zoomedIn = currentScaleProvider() > 1.02f
                val h = height.coerceAtLeast(1).toFloat()
                // Reserve top & bottom bands so YouTube's seekbar scrub and top chrome stay responsive
                val inVideoBody = downY in (h * 0.14f)..(h * 0.74f)
                if (zoomedIn && inVideoBody) {
                    val dist = hypot((ev.x - downX).toDouble(), (ev.y - downY).toDouble())
                    if (dist > touchSlop) {
                        isGesturing = true
                        lastPanX = ev.x
                        lastPanY = ev.y
                        parent?.requestDisallowInterceptTouchEvent(true)
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isGesturing = false
                isPinching = false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!zoomEnabled) return super.onTouchEvent(event)

        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastPanX = event.x
                lastPanY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                isPinching = true
                val (cx, cy) = computeCentroid(event)
                lastFocusX = cx
                lastFocusY = cy
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !scaleDetector.isInProgress && !isPinching) {
                    val w = width.coerceAtLeast(1).toFloat()
                    val h = height.coerceAtLeast(1).toFloat()
                    val dx = event.x - lastPanX
                    val dy = event.y - lastPanY
                    if (currentScaleProvider() > 1.02f && (dx != 0f || dy != 0f)) {
                        listener?.onPanBy(dx / w, dy / h)
                    }
                    lastPanX = event.x
                    lastPanY = event.y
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
                }
                if (event.pointerCount - 1 < 2) {
                    isPinching = false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isGesturing = false
                isPinching = false
                listener?.onGestureEnd()
            }
        }
        return true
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
