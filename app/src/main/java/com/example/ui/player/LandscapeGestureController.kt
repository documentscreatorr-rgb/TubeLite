package com.example.ui.player

import android.content.Context
import android.content.res.ColorStateList
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.core.view.isVisible
import com.example.R
import com.example.databinding.LayoutLandscapeGestureHudBinding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Handles invisible left-side brightness (1-100%), right-side 200% volume (0-200%),
 * and horizontal left/right swipe-to-seek gestures with an enhanced frosted percentage / seek HUD
 * that animates smoothly during active touch dragging and fades out automatically.
 */
class LandscapeGestureController(
    private val context: Context,
    private val window: Window,
    private val binding: LayoutLandscapeGestureHudBinding
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hidePillSmoothly() }

    private var brightnessValue: Float = -1f
    private var volumeNorm: Float = -1f // 0.0f..1.0f = system volume; 1.0f..2.0f = LoudnessEnhancer boost
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var lastAppliedStreamStep: Int = -1

    private var seekActive: Boolean = false
    private var seekAnchorSec: Int = 0
    private var seekDurationSec: Int = 0
    private var seekLastDxNorm: Float = 0f
    private var seekTargetSec: Int = 0

    fun setPortraitPosition(inPortraitWatch: Boolean) {
        val lp = binding.gestureHudRoot.layoutParams as? ConstraintLayout.LayoutParams ?: return
        val desiredBias = if (inPortraitWatch) 0.16f else 0.5f
        if (abs(lp.verticalBias - desiredBias) > 0.01f) {
            lp.verticalBias = desiredBias
            binding.gestureHudRoot.layoutParams = lp
        }
    }

    fun beginBrightnessGesture() {
        seekActive = false
        if (brightnessValue < 0f) {
            brightnessValue = readInitialBrightness()
        }
        showBrightnessPill()
    }

    fun adjustBrightnessBy(deltaNorm: Float) {
        if (brightnessValue < 0f) {
            brightnessValue = readInitialBrightness()
        }
        brightnessValue = (brightnessValue + deltaNorm).coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        applyWindowBrightness(brightnessValue)
        showBrightnessPill()
    }

    fun beginVolumeGesture() {
        seekActive = false
        syncVolumeFromSystemIfNeeded()
        showVolumePill()
    }

    fun adjustVolumeBy(deltaNorm: Float) {
        syncVolumeFromSystemIfNeeded()
        volumeNorm = (volumeNorm + deltaNorm).coerceIn(0f, MAX_VOLUME_NORM)
        applySystemVolumeAndBoost(volumeNorm)
        showVolumePill()
    }

    fun beginSeekGesture(currentSec: Int, durationSec: Int) {
        seekActive = true
        seekAnchorSec = currentSec.coerceAtLeast(0)
        seekDurationSec = durationSec.coerceAtLeast(0)
        seekLastDxNorm = 0f
        seekTargetSec = seekAnchorSec
        showSeekPill(deltaSec = 0)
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

    fun finishSeekGesture(commit: Boolean): Int? {
        val wasActive = seekActive
        val delta = seekTargetSec - seekAnchorSec
        val target = seekTargetSec
        seekActive = false
        onGestureEnd()
        return if (commit && wasActive && abs(delta) >= 1) target else null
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
        showSeekPill(deltaSec = target - seekAnchorSec)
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

    fun release() {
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

    private fun showBrightnessPill() {
        val pct = (brightnessValue * 100f).roundToInt().coerceIn(1, 100)
        val warmAmber = 0xFFFFD54F.toInt()
        val warmBadgeBg = 0x33FFD54F
        binding.gestureIconBadge.backgroundTintList = ColorStateList.valueOf(warmBadgeBg)
        binding.ivGestureIcon.setImageResource(R.drawable.ic_brightness)
        binding.ivGestureIcon.imageTintList = ColorStateList.valueOf(warmAmber)
        binding.ivGestureIcon.contentDescription = context.getString(R.string.cd_gesture_brightness)
        binding.tvGestureLabel.text = context.getString(R.string.gesture_label_brightness)
        binding.tvGestureLabel.setTextColor(0xF2FFFFFF.toInt())
        binding.tvGestureSubBadge.isVisible = false
        binding.tvGestureValue.text = context.getString(R.string.gesture_percent_value, pct)
        binding.tvGestureValue.setTextColor(0xFFFFFFFF.toInt())
        binding.gestureProgressBar.max = 100
        binding.gestureProgressBar.progress = pct
        binding.gestureProgressBar.progressTintList = ColorStateList.valueOf(warmAmber)
        revealPill()
    }

    private fun showVolumePill() {
        val pct = (volumeNorm * 100f).roundToInt().coerceIn(0, 200)
        val isBoost = pct > 100
        val accentColor = when {
            isBoost -> 0xFFFF453A.toInt()
            pct == 0 -> 0xB3FFFFFF.toInt()
            else -> 0xFF64D2FF.toInt()
        }
        val badgeTint = when {
            isBoost -> 0x3DFF453A
            pct == 0 -> 0x1FFFFFFF
            else -> 0x3364D2FF
        }
        binding.gestureIconBadge.backgroundTintList = ColorStateList.valueOf(badgeTint)
        binding.ivGestureIcon.setImageResource(
            if (pct == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up
        )
        binding.ivGestureIcon.imageTintList = ColorStateList.valueOf(accentColor)
        binding.ivGestureIcon.contentDescription = context.getString(R.string.cd_gesture_volume)
        binding.tvGestureLabel.text = context.getString(
            if (isBoost) R.string.gesture_label_volume_boost else R.string.gesture_label_volume
        )
        binding.tvGestureLabel.setTextColor(if (isBoost) 0xFFFF8A80.toInt() else 0xF2FFFFFF.toInt())
        when {
            isBoost -> {
                binding.tvGestureSubBadge.isVisible = true
                binding.tvGestureSubBadge.text = context.getString(R.string.gesture_badge_boost)
                binding.tvGestureSubBadge.setTextColor(0xFFFF8A80.toInt())
            }
            pct == 0 -> {
                binding.tvGestureSubBadge.isVisible = true
                binding.tvGestureSubBadge.text = context.getString(R.string.gesture_badge_muted)
                binding.tvGestureSubBadge.setTextColor(0xB3FFFFFF.toInt())
            }
            else -> {
                binding.tvGestureSubBadge.isVisible = false
            }
        }
        binding.tvGestureValue.text = context.getString(R.string.gesture_percent_value, pct)
        binding.tvGestureValue.setTextColor(if (isBoost) 0xFFFF6E64.toInt() else 0xFFFFFFFF.toInt())
        binding.gestureProgressBar.max = 200
        binding.gestureProgressBar.progress = pct
        binding.gestureProgressBar.progressTintList = ColorStateList.valueOf(accentColor)
        revealPill()
    }

    private fun showSeekPill(deltaSec: Int) {
        val isForward = deltaSec >= 0
        val accentColor = 0xFFFF3B30.toInt()
        val badgeTint = 0x38FF3B30
        binding.gestureIconBadge.backgroundTintList = ColorStateList.valueOf(badgeTint)
        binding.ivGestureIcon.setImageResource(
            if (isForward) R.drawable.ic_fast_forward else R.drawable.ic_fast_rewind
        )
        binding.ivGestureIcon.imageTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
        binding.ivGestureIcon.contentDescription = context.getString(R.string.cd_gesture_seek)
        binding.tvGestureLabel.text = context.getString(
            if (isForward) R.string.gesture_label_seek_forward else R.string.gesture_label_seek_rewind
        )
        binding.tvGestureLabel.setTextColor(0xF2FFFFFF.toInt())

        if (seekDurationSec > 0) {
            binding.tvGestureSubBadge.isVisible = true
            binding.tvGestureSubBadge.text = context.getString(
                R.string.gesture_seek_time_pair,
                formatTime(seekTargetSec),
                formatTime(seekDurationSec)
            )
            binding.tvGestureSubBadge.setTextColor(0xCCFFFFFF.toInt())
            binding.gestureProgressBar.max = seekDurationSec.coerceAtLeast(1)
            binding.gestureProgressBar.progress = seekTargetSec.coerceIn(0, seekDurationSec)
        } else {
            binding.tvGestureSubBadge.isVisible = true
            binding.tvGestureSubBadge.text = formatTime(seekTargetSec)
            binding.tvGestureSubBadge.setTextColor(0xCCFFFFFF.toInt())
            binding.gestureProgressBar.max = 100
            binding.gestureProgressBar.progress = (50 + deltaSec).coerceIn(0, 100)
        }
        binding.gestureProgressBar.progressTintList = ColorStateList.valueOf(accentColor)

        val absDelta = abs(deltaSec)
        binding.tvGestureValue.text = if (isForward) {
            context.getString(R.string.gesture_seek_delta_plus, absDelta)
        } else {
            context.getString(R.string.gesture_seek_delta_minus, absDelta)
        }
        binding.tvGestureValue.setTextColor(0xFFFFFFFF.toInt())
        revealPill()
    }

    private fun revealPill() {
        handler.removeCallbacks(hideRunnable)
        val root = binding.gestureHudRoot
        root.animate().cancel()
        if (!root.isVisible) {
            root.alpha = 0f
            root.scaleX = 0.90f
            root.scaleY = 0.90f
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

    private fun hidePillSmoothly() {
        val root = binding.gestureHudRoot
        if (!root.isVisible) return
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

    private fun hideImmediate() {
        val root = binding.gestureHudRoot
        root.animate().cancel()
        root.isVisible = false
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
    }

    private fun formatTime(sec: Int): String {
        val total = sec.coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%d:%02d", m, s)
        }
    }

    companion object {
        private const val MIN_BRIGHTNESS = 0.01f
        private const val MAX_BRIGHTNESS = 1.0f
        private const val MAX_VOLUME_NORM = 2.0f
        private const val MAX_BOOST_MB = 950
        private const val AUTO_HIDE_MS = 750L
    }
}
