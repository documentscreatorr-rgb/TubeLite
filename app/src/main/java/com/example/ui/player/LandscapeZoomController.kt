package com.example.ui.player

import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.animation.DecelerateInterpolator
import androidx.core.view.isVisible
import com.example.R
import com.example.databinding.LayoutLandscapeZoomHudBinding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Coordinates landscape playing video Zoom-to-Fill, percentage Zoom In/Out HUD feedback,
 * frame-coalesced smooth CSS transform updates, and strictly post-fill panning.
 */
class LandscapeZoomController(
    private val binding: LayoutLandscapeZoomHudBinding,
    private val onApplyZoomToWeb: (scale: Float, panNormX: Float, panNormY: Float, animated: Boolean) -> Unit,
    private val onQueryFillScale: (callback: (Float) -> Unit) -> Unit,
    private val onZoomStateChanged: ((scale: Float, isZoomedOrFilled: Boolean) -> Unit)? = null
) {

    var isActive: Boolean = false
        private set

    var scale: Float = MIN_SCALE
        private set

    var isHudSuppressed: Boolean = false
        private set

    val fillScale: Float
        get() = cachedFillScale

    private var panNormX: Float = 0f
    private var panNormY: Float = 0f
    private var cachedFillScale: Float = DEFAULT_FILL_SCALE

    private var pendingDispatch = false
    private var dispatchScheduled = false
    private var pendingScale = MIN_SCALE
    private var pendingPanX = 0f
    private var pendingPanY = 0f

    private val handler = Handler(Looper.getMainLooper())
    private val hideBadgeRunnable = Runnable { hideBadgeSmoothly() }
    private val choreographer: Choreographer by lazy(LazyThreadSafetyMode.NONE) {
        Choreographer.getInstance()
    }
    private val frameCallback = Choreographer.FrameCallback {
        dispatchScheduled = false
        if (!pendingDispatch) return@FrameCallback
        pendingDispatch = false
        if (isActive) {
            onApplyZoomToWeb(pendingScale, pendingPanX, pendingPanY, false)
        }
    }

    fun setup() {
        binding.zoomHudRoot.animate().cancel()
        binding.tvZoomStatusBadge.animate().cancel()
        binding.zoomControlPill.isVisible = false
        binding.zoomHudRoot.isVisible = false
        binding.tvZoomStatusBadge.isVisible = false
        updateButtonsUi()
    }

    fun setHudSuppressed(suppressed: Boolean) {
        if (isHudSuppressed == suppressed) return
        isHudSuppressed = suppressed
        handler.removeCallbacks(hideBadgeRunnable)
        binding.zoomHudRoot.animate().cancel()
        binding.tvZoomStatusBadge.animate().cancel()
        if (suppressed) {
            binding.zoomHudRoot.isVisible = false
            binding.zoomHudRoot.alpha = 1f
            binding.tvZoomStatusBadge.isVisible = false
            binding.tvZoomStatusBadge.alpha = 1f
        }
    }

    fun activate(showHudImmediately: Boolean = true) {
        val newlyActivated = !isActive
        isActive = true
        binding.zoomControlPill.isVisible = false
        refreshFillScale()
        if (newlyActivated) {
            flushZoomImmediate(scale, panNormX, panNormY, animated = false)
        }
        updateButtonsUi()
        if (!showHudImmediately) {
            binding.zoomHudRoot.isVisible = false
            binding.tvZoomStatusBadge.isVisible = false
        }
    }

    fun deactivate(resetZoom: Boolean = true) {
        isActive = false
        isHudSuppressed = false
        cancelPendingFrameDispatch()
        handler.removeCallbacks(hideBadgeRunnable)
        binding.zoomHudRoot.animate().cancel()
        binding.tvZoomStatusBadge.animate().cancel()
        binding.zoomHudRoot.isVisible = false
        binding.zoomHudRoot.alpha = 1f
        binding.tvZoomStatusBadge.isVisible = false
        if (resetZoom) {
            scale = MIN_SCALE
            panNormX = 0f
            panNormY = 0f
            onApplyZoomToWeb(MIN_SCALE, 0f, 0f, false)
            updateButtonsUi()
        }
    }

    fun refreshFillScale() {
        if (!isActive) return
        onQueryFillScale { measured ->
            if (measured.isFinite() && measured in 1.05f..MAX_SCALE) {
                cachedFillScale = measured
                if (scale <= cachedFillScale + PAN_UNLOCK_EPSILON) {
                    panNormX = 0f
                    panNormY = 0f
                }
                updateButtonsUi()
            }
        }
    }

    fun toggleOriginalAndFill(): Boolean {
        if (!isActive || isHudSuppressed) return false
        val target = if (scale > 1.03f) MIN_SCALE else cachedFillScale
        setZoom(target, 0f, 0f, animated = true, showBadge = true)
        return target > 1.03f
    }

    fun onSurfaceTouched() = Unit

    fun applyPinchScaleFactor(factor: Float) {
        if (!isActive || isHudSuppressed) return
        val next = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        setZoom(next, panNormX, panNormY, animated = false, showBadge = true)
    }

    fun applyPanDelta(deltaNormX: Float, deltaNormY: Float) {
        if (!isActive || scale <= cachedFillScale + PAN_UNLOCK_EPSILON) return
        val maxPan = ((scale - 1f) / 2f).coerceAtLeast(0f)
        val nextX = (panNormX + deltaNormX).coerceIn(-maxPan, maxPan)
        val nextY = (panNormY + deltaNormY).coerceIn(-maxPan, maxPan)
        setZoom(scale, nextX, nextY, animated = false, showBadge = false)
    }

    fun onGestureEnd() {
        if (!isActive) return
        when {
            scale < SNAP_TO_ORIGINAL_THRESHOLD -> {
                setZoom(MIN_SCALE, 0f, 0f, animated = true, showBadge = true)
            }
            scale <= cachedFillScale + FILL_SNAP_BAND && scale >= SNAP_TO_ORIGINAL_THRESHOLD -> {
                setZoom(cachedFillScale, 0f, 0f, animated = true, showBadge = true)
            }
            else -> {
                flushZoomImmediate(scale, panNormX, panNormY, animated = false)
                if (binding.tvZoomStatusBadge.isVisible) {
                    scheduleBadgeAutoHide()
                }
            }
        }
    }

    private fun setZoom(
        nextScale: Float,
        nextPanX: Float,
        nextPanY: Float,
        animated: Boolean,
        showBadge: Boolean
    ) {
        val prevScale = scale
        val clampedScale = nextScale.coerceIn(MIN_SCALE, MAX_SCALE)
        val panUnlocked = clampedScale > (cachedFillScale + PAN_UNLOCK_EPSILON)

        val resolvedPanX: Float
        val resolvedPanY: Float
        if (!panUnlocked) {
            resolvedPanX = 0f
            resolvedPanY = 0f
        } else {
            val maxPan = ((clampedScale - 1f) / 2f).coerceAtLeast(0f)
            var candidateX = nextPanX
            var candidateY = nextPanY
            // When zooming back down toward Zoom-to-Fill, glide pan smoothly back toward center
            if (clampedScale < prevScale && prevScale > cachedFillScale + PAN_UNLOCK_EPSILON) {
                val denom = (prevScale - cachedFillScale).coerceAtLeast(0.05f)
                val ratio = ((clampedScale - cachedFillScale) / denom).coerceIn(0f, 1f)
                candidateX *= ratio
                candidateY *= ratio
            }
            resolvedPanX = candidateX.coerceIn(-maxPan, maxPan)
            resolvedPanY = candidateY.coerceIn(-maxPan, maxPan)
        }

        scale = clampedScale
        panNormX = resolvedPanX
        panNormY = resolvedPanY

        if (animated) {
            flushZoomImmediate(scale, panNormX, panNormY, animated = true)
        } else {
            scheduleFrameDispatch(scale, panNormX, panNormY)
        }
        updateButtonsUi()
        if (showBadge) {
            showZoomBadge()
        }
    }

    private fun scheduleFrameDispatch(s: Float, px: Float, py: Float) {
        pendingScale = s
        pendingPanX = px
        pendingPanY = py
        pendingDispatch = true
        if (!dispatchScheduled) {
            dispatchScheduled = true
            choreographer.postFrameCallback(frameCallback)
        }
    }

    private fun flushZoomImmediate(s: Float, px: Float, py: Float, animated: Boolean) {
        cancelPendingFrameDispatch()
        onApplyZoomToWeb(s, px, py, animated)
    }

    private fun cancelPendingFrameDispatch() {
        pendingDispatch = false
        if (dispatchScheduled) {
            dispatchScheduled = false
            choreographer.removeFrameCallback(frameCallback)
        }
    }

    private fun updateButtonsUi() {
        val ctx = binding.root.context
        val atMin = scale <= 1.03f
        val isFillMatch = !atMin && scale <= cachedFillScale + PAN_UNLOCK_EPSILON

        binding.btnZoomOut.alpha = if (atMin) 0.45f else 1.0f
        binding.btnZoomIn.alpha = if (scale >= MAX_SCALE - 0.02f) 0.45f else 1.0f
        binding.btnZoomPreset.text = when {
            atMin -> ctx.getString(R.string.zoom_label_original)
            isFillMatch -> ctx.getString(R.string.zoom_label_fill)
            else -> String.format(Locale.US, "%.1f×", scale)
        }
        onZoomStateChanged?.invoke(scale, !atMin)
    }

    private fun showZoomBadge() {
        if (isHudSuppressed) return
        val ctx = binding.root.context
        val badgeText = when {
            scale <= 1.03f -> ctx.getString(R.string.zoom_badge_original)
            scale <= cachedFillScale + PAN_UNLOCK_EPSILON -> ctx.getString(R.string.zoom_badge_to_fill)
            else -> {
                val pct = (scale * 100f).roundToInt().coerceAtLeast(101)
                ctx.getString(R.string.zoom_badge_percent, pct)
            }
        }

        binding.zoomControlPill.isVisible = false
        binding.tvZoomStatusBadge.text = badgeText
        binding.zoomHudRoot.animate().cancel()
        binding.tvZoomStatusBadge.animate().cancel()

        if (!binding.zoomHudRoot.isVisible || !binding.tvZoomStatusBadge.isVisible) {
            binding.zoomHudRoot.alpha = 0f
            binding.zoomHudRoot.scaleX = 0.94f
            binding.zoomHudRoot.scaleY = 0.94f
            binding.zoomHudRoot.isVisible = true
            binding.tvZoomStatusBadge.isVisible = true
            binding.tvZoomStatusBadge.alpha = 1f
            binding.zoomHudRoot.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setInterpolator(DecelerateInterpolator())
                .setDuration(110L)
                .start()
        } else {
            binding.zoomHudRoot.alpha = 1f
            binding.zoomHudRoot.scaleX = 1f
            binding.zoomHudRoot.scaleY = 1f
            binding.tvZoomStatusBadge.alpha = 1f
        }
        scheduleBadgeAutoHide()
    }

    private fun scheduleBadgeAutoHide() {
        handler.removeCallbacks(hideBadgeRunnable)
        handler.postDelayed(hideBadgeRunnable, BADGE_AUTO_HIDE_MS)
    }

    private fun hideBadgeSmoothly() {
        if (!binding.zoomHudRoot.isVisible) return
        binding.zoomHudRoot.animate().cancel()
        binding.zoomHudRoot.animate()
            .alpha(0f)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(190L)
            .withEndAction {
                binding.tvZoomStatusBadge.isVisible = false
                binding.zoomHudRoot.isVisible = false
                binding.zoomHudRoot.alpha = 1f
                binding.zoomHudRoot.scaleX = 1f
                binding.zoomHudRoot.scaleY = 1f
            }
            .start()
    }

    companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 4.0f
        private const val DEFAULT_FILL_SCALE = 1.25f
        private const val PAN_UNLOCK_EPSILON = ZoomableFrameLayout.PAN_UNLOCK_EPSILON
        private const val FILL_SNAP_BAND = 0.06f
        private const val SNAP_TO_ORIGINAL_THRESHOLD = 1.06f
        private const val BADGE_AUTO_HIDE_MS = 1350L
    }
}
