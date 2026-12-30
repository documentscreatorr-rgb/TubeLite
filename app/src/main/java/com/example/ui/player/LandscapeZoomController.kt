package com.example.ui.player

import android.os.Handler
import android.os.Looper
import androidx.core.view.isVisible
import com.example.R
import com.example.databinding.LayoutLandscapeZoomHudBinding
import java.util.Locale
import kotlin.math.abs

/**
 * Coordinates landscape playing video Zoom In / Zoom Out state, auto-hiding HUD controls,
 * Fill-to-screen toggling, and JS CSS transform updates.
 */
class LandscapeZoomController(
    private val binding: LayoutLandscapeZoomHudBinding,
    private val onApplyZoomToWeb: (scale: Float, panNormX: Float, panNormY: Float, animated: Boolean) -> Unit,
    private val onQueryFillScale: (callback: (Float) -> Unit) -> Unit
) {

    var isActive: Boolean = false
        private set

    var scale: Float = MIN_SCALE
        private set

    var isHudSuppressed: Boolean = false
        private set

    private var panNormX: Float = 0f
    private var panNormY: Float = 0f
    private var cachedFillScale: Float = DEFAULT_FILL_SCALE

    private val handler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable { hideHudSmoothly() }
    private val hideBadgeRunnable = Runnable { hideBadgeSmoothly() }

    fun setup() {
        binding.zoomHudRoot.animate().cancel()
        binding.tvZoomStatusBadge.animate().cancel()
        binding.zoomHudRoot.isVisible = false
        binding.tvZoomStatusBadge.isVisible = false
        updateButtonsUi()
    }

    fun setHudSuppressed(suppressed: Boolean) {
        if (isHudSuppressed == suppressed) return
        isHudSuppressed = suppressed
        handler.removeCallbacks(hideHudRunnable)
        handler.removeCallbacks(hideBadgeRunnable)
        binding.zoomHudRoot.animate().cancel()
        binding.tvZoomStatusBadge.animate().cancel()
        binding.zoomHudRoot.isVisible = false
        binding.zoomHudRoot.alpha = 1f
        binding.tvZoomStatusBadge.isVisible = false
        binding.tvZoomStatusBadge.alpha = 1f
    }

    fun activate(showHudImmediately: Boolean = true) {
        val newlyActivated = !isActive
        isActive = true
        refreshFillScale()
        if (newlyActivated) {
            onApplyZoomToWeb(scale, panNormX, panNormY, false)
        }
        updateButtonsUi()
        binding.zoomHudRoot.isVisible = false
        binding.tvZoomStatusBadge.isVisible = false
    }

    fun deactivate(resetZoom: Boolean = true) {
        isActive = false
        isHudSuppressed = false
        handler.removeCallbacks(hideHudRunnable)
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
                updateButtonsUi()
            }
        }
    }

    fun onSurfaceTouched() = Unit

    fun applyPinchScaleFactor(factor: Float) {
        if (!isActive || isHudSuppressed) return
        val next = (scale * factor).coerceIn(MIN_SCALE, MAX_SCALE)
        setZoom(next, panNormX, panNormY, animated = false, showBadge = false)
    }

    fun applyPanDelta(deltaNormX: Float, deltaNormY: Float) {
        if (!isActive || scale <= 1.01f) return
        val maxPan = ((scale - 1f) / 2f).coerceAtLeast(0f)
        val nextX = (panNormX + deltaNormX).coerceIn(-maxPan, maxPan)
        val nextY = (panNormY + deltaNormY).coerceIn(-maxPan, maxPan)
        setZoom(scale, nextX, nextY, animated = false, showBadge = false)
    }

    fun onGestureEnd() {
        if (!isActive) return
        if (scale < SNAP_TO_ORIGINAL_THRESHOLD) {
            setZoom(MIN_SCALE, 0f, 0f, animated = true, showBadge = false)
        } else if (abs(scale - cachedFillScale) < 0.04f) {
            setZoom(cachedFillScale, panNormX, panNormY, animated = true, showBadge = false)
        }
    }

    private fun setZoom(
        nextScale: Float,
        nextPanX: Float,
        nextPanY: Float,
        animated: Boolean,
        showBadge: Boolean
    ) {
        val clampedScale = nextScale.coerceIn(MIN_SCALE, MAX_SCALE)
        val maxPan = ((clampedScale - 1f) / 2f).coerceAtLeast(0f)
        scale = clampedScale
        panNormX = if (clampedScale <= 1.005f) 0f else nextPanX.coerceIn(-maxPan, maxPan)
        panNormY = if (clampedScale <= 1.005f) 0f else nextPanY.coerceIn(-maxPan, maxPan)

        onApplyZoomToWeb(scale, panNormX, panNormY, animated)
        updateButtonsUi()
        if (showBadge) {
            showZoomBadge()
        }
    }

    private fun updateButtonsUi() {
        val ctx = binding.root.context
        val atMin = scale <= 1.02f
        val atMax = scale >= MAX_SCALE - 0.02f
        val isFillMatch = !atMin && abs(scale - cachedFillScale) <= 0.05f

        binding.btnZoomOut.alpha = if (atMin) 0.45f else 1.0f
        binding.btnZoomIn.alpha = if (atMax) 0.45f else 1.0f
        binding.btnZoomPreset.text = when {
            atMin -> ctx.getString(R.string.zoom_label_original)
            isFillMatch -> ctx.getString(R.string.zoom_label_fill)
            else -> String.format(Locale.US, "%.1f×", scale)
        }
    }

    private fun showZoomBadge() {
        binding.tvZoomStatusBadge.isVisible = false
    }

    private fun hideHudSmoothly() {
        binding.zoomHudRoot.isVisible = false
    }

    private fun hideBadgeSmoothly() {
        binding.tvZoomStatusBadge.isVisible = false
    }

    companion object {
        const val MIN_SCALE = 1.0f
        const val MAX_SCALE = 4.0f
        private const val DEFAULT_FILL_SCALE = 1.25f
        private const val BUTTON_ZOOM_STEP = 0.35f
        private const val SNAP_TO_ORIGINAL_THRESHOLD = 1.06f
        private const val HUD_AUTO_HIDE_MS = 4000L
        private const val BADGE_AUTO_HIDE_MS = 1800L
    }
}
