package com.example.ui.player

import android.content.Context
import android.content.res.ColorStateList
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.core.view.isVisible
import com.example.R
import com.example.databinding.LayoutVerticalGestureMeterBinding
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Handles invisible left-side brightness (1-100%) shown vertically on the left,
 * right-side 200% volume (0-200%) shown vertically on the right,
 * and native horizontal left/right swipe-to-seek calculations (driving YouTube's native scrubber bar
 * directly without a separate fast-forward overlay).
 */
class LandscapeGestureController(
    private val context: Context,
    private val window: Window,
    private val brightnessBinding: LayoutVerticalGestureMeterBinding,
    private val volumeBinding: LayoutVerticalGestureMeterBinding
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hideAllSmoothly() }

    private var brightnessValue: Float = -1f
    private var volumeNorm: Float = -1f // 0.0f..1.0f = system volume; 1.0f..2.0f = LoudnessEnhancer boost
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var lastAppliedStreamStep: Int = -1

    private var seekActive: Boolean = false
    private var seekAnchorSec: Int = 0
    private var seekDurationSec: Int = 0
    private var seekLastDxNorm: Float = 0f
    private var seekTargetSec: Int = 0
    private var lastDispatchedSeekSec: Int = -1
    private var lastLiveSeekDispatchMs: Long = 0L
    private var hasDispatchedLiveSeek: Boolean = false

    fun beginBrightnessGesture() {
        seekActive = false
        if (brightnessValue < 0f) {
            brightnessValue = readInitialBrightness()
        }
        showBrightnessMeter()
    }

    fun adjustBrightnessBy(deltaNorm: Float) {
        if (brightnessValue < 0f) {
            brightnessValue = readInitialBrightness()
        }
        brightnessValue = (brightnessValue + deltaNorm).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        applyWindowBrightness(brightnessValue)
        showBrightnessMeter()
    }

    fun beginVolumeGesture() {
        seekActive = false
        syncVolumeFromSystemIfNeeded()
        showVolumeMeter()
    }

    fun adjustVolumeBy(deltaNorm: Float) {
        syncVolumeFromSystemIfNeeded()
        volumeNorm = (volumeNorm + deltaNorm).coerceIn(0f, MAX_VOLUME_NORM)
        applySystemVolumeAndBoost(volumeNorm)
        showVolumeMeter()
    }

    fun beginSeekGesture(currentSec: Int, durationSec: Int) {
        hideImmediate()
        seekActive = true
        seekAnchorSec = currentSec.coerceAtLeast(0)
        seekDurationSec = durationSec.coerceAtLeast(0)
        seekLastDxNorm = 0f
        seekTargetSec = seekAnchorSec
        lastDispatchedSeekSec = -1
        lastLiveSeekDispatchMs = 0L
        hasDispatchedLiveSeek = false
    }

    fun updateSeekAnchor(liveCurrentSec: Int, liveDurationSec: Int) {
        if (!seekActive) return
        if (liveCurrentSec >= 0) {
            seekAnchorSec = liveCurrentSec
        }
        if (liveDurationSec > 0) {
            seekDurationSec = liveDurationSec
        }
        recomputeSeekTarget()
    }

    fun adjustSeekBy(totalDxNorm: Float): Int {
        if (!seekActive) {
            beginSeekGesture(seekAnchorSec, seekDurationSec)
        }
        seekLastDxNorm = totalDxNorm
        return recomputeSeekTarget()
    }

    fun shouldDispatchLiveSeek(targetSec: Int, nowMs: Long = SystemClock.uptimeMillis()): Boolean {
        if (!seekActive) return false
        if (targetSec == lastDispatchedSeekSec) return false
        if (nowMs - lastLiveSeekDispatchMs < LIVE_SEEK_THROTTLE_MS && lastLiveSeekDispatchMs > 0L) {
            return false
        }
        lastDispatchedSeekSec = targetSec
        lastLiveSeekDispatchMs = nowMs
        hasDispatchedLiveSeek = true
        return true
    }

    fun finishSeekGesture(commit: Boolean): Int? {
        val wasActive = seekActive
        val delta = seekTargetSec - seekAnchorSec
        val target = seekTargetSec
        val didLiveSeek = hasDispatchedLiveSeek
        seekActive = false
        lastDispatchedSeekSec = -1
        lastLiveSeekDispatchMs = 0L
        hasDispatchedLiveSeek = false
        return when {
            commit && wasActive && abs(delta) >= 1 -> target
            !commit && wasActive && didLiveSeek -> seekAnchorSec
            else -> null
        }
    }

    private fun recomputeSeekTarget(): Int {
        val fullSweepSec = when {
            seekDurationSec in 1..120 -> maxOf(15f, seekDurationSec * 0.65f)
            seekDurationSec in 121..900 -> 90f
            seekDurationSec > 900 -> minOf(180f, seekDurationSec * 0.25f)
            else -> 90f
        }
        val rawDelta = (seekLastDxNorm * fullSweepSec).roundToInt()
        val maxSec = if (seekDurationSec > 1) seekDurationSec - 1 else Int.MAX_VALUE
        val target = (seekAnchorSec + rawDelta).coerceIn(0, maxSec)
        seekTargetSec = target
        return target
    }

    fun onGestureEnd() {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, AUTO_HIDE_MS)
    }

    fun resetBrightnessOverrideOnPortrait() {
        brightnessValue = -1f
        val lp = window.attributes
        if (lp.screenBrightness >= 0f) {
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            runCatching { window.attributes = lp }
        }
        if (!seekActive) {
            hideImmediate()
        }
    }

    fun hideImmediate() {
        handler.removeCallbacks(hideRunnable)
        hideViewImmediate(brightnessBinding.verticalMeterRoot)
        hideViewImmediate(volumeBinding.verticalMeterRoot)
    }

    fun release() {
        seekActive = false
        handler.removeCallbacks(hideRunnable)
        hideImmediate()
        runCatching {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        }
        loudnessEnhancer = null
    }

    private fun readInitialBrightness(): Float {
        val currentWindow = window.attributes.screenBrightness
        if (currentWindow in 0f..1f) {
            return currentWindow.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        }
        val sys = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        return (sys / 255f).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
    }

    private fun applyWindowBrightness(value: Float) {
        val lp = window.attributes
        lp.screenBrightness = value.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        runCatching { window.attributes = lp }
    }

    private fun syncVolumeFromSystemIfNeeded() {
        val am = audioManager ?: run {
            if (volumeNorm < 0f) volumeNorm = 0.5f
            return
        }
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, maxVol)
        if (volumeNorm < 0f) {
            volumeNorm = (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
            lastAppliedStreamStep = curVol
        } else if (curVol < maxVol && curVol != lastAppliedStreamStep) {
            volumeNorm = (curVol.toFloat() / maxVol.toFloat()).coerceIn(0f, 1f)
            lastAppliedStreamStep = curVol
            applyLoudnessBoost(0f)
        }
    }

    private fun applySystemVolumeAndBoost(targetNorm: Float) {
        val am = audioManager
        if (am != null) {
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            val streamFraction = targetNorm.coerceIn(0f, 1f)
            val targetStep = (streamFraction * maxVol).roundToInt().coerceIn(0, maxVol)
            if (targetStep != lastAppliedStreamStep) {
                lastAppliedStreamStep = targetStep
                runCatching {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetStep, 0)
                }
            }
        }
        val boostFraction = (targetNorm - 1f).coerceIn(0f, 1f)
        applyLoudnessBoost(boostFraction)
    }

    private fun applyLoudnessBoost(boostFraction: Float) {
        if (boostFraction <= 0.01f) {
            runCatching {
                loudnessEnhancer?.setTargetGain(0)
                loudnessEnhancer?.enabled = false
            }
            return
        }
        runCatching {
            val enhancer = loudnessEnhancer ?: LoudnessEnhancer(0).also {
                loudnessEnhancer = it
            }
            val gainMb = (boostFraction * MAX_BOOST_MB).roundToInt().coerceIn(0, MAX_BOOST_MB)
            enhancer.setTargetGain(gainMb)
            if (!enhancer.enabled) {
                enhancer.enabled = true
            }
        }
    }

    private fun showBrightnessMeter() {
        hideViewImmediate(volumeBinding.verticalMeterRoot)

        val pct = (brightnessValue * 100f).roundToInt().coerceIn(1, 100)
        val skyBlue = 0xFF60A5FA.toInt()
        val iceBlueText = 0xFFEAF2FF.toInt()

        brightnessBinding.tvVerticalPercent.text = context.getString(R.string.gesture_percent_value, pct)
        brightnessBinding.tvVerticalPercent.setTextColor(iceBlueText)
        brightnessBinding.tvVerticalTag.isVisible = false
        brightnessBinding.ivVerticalIcon.setImageResource(R.drawable.ic_brightness)
        brightnessBinding.ivVerticalIcon.imageTintList = ColorStateList.valueOf(skyBlue)
        brightnessBinding.ivVerticalIcon.contentDescription = context.getString(R.string.cd_gesture_brightness)
        updateVerticalFillBar(brightnessBinding, fraction = pct / 100f, fillColor = skyBlue)
        revealHudView(brightnessBinding.verticalMeterRoot)
    }

    private fun showVolumeMeter() {
        hideViewImmediate(brightnessBinding.verticalMeterRoot)

        val pct = (volumeNorm * 100f).roundToInt().coerceIn(0, 200)
        val isBoost = pct > 100
        val accentColor = when {
            isBoost -> 0xFF38BDF8.toInt()
            pct == 0 -> 0xB3DCEBFF.toInt()
            else -> 0xFF2584FF.toInt()
        }

        volumeBinding.tvVerticalPercent.text = context.getString(R.string.gesture_percent_value, pct)
        volumeBinding.tvVerticalPercent.setTextColor(if (isBoost) 0xFF7DD3FC.toInt() else 0xFFEAF2FF.toInt())
        when {
            isBoost -> {
                volumeBinding.tvVerticalTag.isVisible = true
                volumeBinding.tvVerticalTag.text = context.getString(R.string.gesture_tag_boost)
                volumeBinding.tvVerticalTag.setTextColor(0xFF7DD3FC.toInt())
            }
            pct == 0 -> {
                volumeBinding.tvVerticalTag.isVisible = true
                volumeBinding.tvVerticalTag.text = context.getString(R.string.gesture_badge_muted)
                volumeBinding.tvVerticalTag.setTextColor(0xB3DCEBFF.toInt())
            }
            else -> {
                volumeBinding.tvVerticalTag.isVisible = false
            }
        }
        volumeBinding.ivVerticalIcon.setImageResource(
            if (pct == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up
        )
        volumeBinding.ivVerticalIcon.imageTintList = ColorStateList.valueOf(accentColor)
        volumeBinding.ivVerticalIcon.contentDescription = context.getString(R.string.cd_gesture_volume)
        updateVerticalFillBar(volumeBinding, fraction = pct / 200f, fillColor = accentColor)
        revealHudView(volumeBinding.verticalMeterRoot)
    }

    private fun updateVerticalFillBar(
        meterBinding: LayoutVerticalGestureMeterBinding,
        fraction: Float,
        fillColor: Int
    ) {
        val defaultTrackPx = (132f * context.resources.displayMetrics.density).roundToInt()
        val trackHeightPx = meterBinding.verticalTrackContainer.height.takeIf { it > 0 } ?: defaultTrackPx
        val clampedFraction = fraction.coerceIn(0f, 1f)
        val minVisiblePx = (4f * context.resources.displayMetrics.density).roundToInt()
        val targetHeightPx = if (clampedFraction <= 0f) {
            0
        } else {
            (trackHeightPx * clampedFraction).roundToInt().coerceIn(minVisiblePx, trackHeightPx)
        }
        val fillView = meterBinding.verticalTrackFill
        val lp = fillView.layoutParams
        if (lp.height != targetHeightPx) {
            lp.height = targetHeightPx
            fillView.layoutParams = lp
        }
        fillView.backgroundTintList = ColorStateList.valueOf(fillColor)
    }

    private fun revealHudView(root: View) {
        handler.removeCallbacks(hideRunnable)
        root.animate().cancel()
        if (!root.isVisible) {
            root.alpha = 0f
            root.scaleX = 0.92f
            root.scaleY = 0.92f
            root.isVisible = true
            root.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setInterpolator(DecelerateInterpolator())
                .setDuration(105L)
                .start()
        } else {
            root.alpha = 1f
            root.scaleX = 1f
            root.scaleY = 1f
        }
    }

    private fun hideAllSmoothly() {
        hideViewSmoothly(brightnessBinding.verticalMeterRoot)
        hideViewSmoothly(volumeBinding.verticalMeterRoot)
    }

    private fun hideViewSmoothly(root: View) {
        if (!root.isVisible) return
        root.animate().cancel()
        root.animate()
            .alpha(0f)
            .scaleX(0.94f)
            .scaleY(0.94f)
            .setDuration(190L)
            .withEndAction {
                root.isVisible = false
                root.alpha = 1f
                root.scaleX = 1f
                root.scaleY = 1f
            }
            .start()
    }

    private fun hideViewImmediate(root: View) {
        root.animate().cancel()
        root.isVisible = false
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
    }

    companion object {
        private const val MIN_BRIGHTNESS = 0.01f
        private const val MAX_BRIGHTNESS = 1.0f
        private const val MAX_VOLUME_NORM = 2.0f
        private const val MAX_BOOST_MB = 950
        private const val AUTO_HIDE_MS = 750L
        private const val LIVE_SEEK_THROTTLE_MS = 85L
    }
}
