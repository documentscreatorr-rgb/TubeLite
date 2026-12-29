package com.example.ui.player

import android.content.Context
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Window
import android.view.WindowManager
import androidx.core.view.isVisible
import com.example.R
import com.example.databinding.LayoutLandscapeGestureHudBinding
import kotlin.math.roundToInt

/**
 * Handles invisible left-side brightness (0-100%) and right-side 200% volume (0-200%)
 * vertical swipe gestures in landscape playback mode, with a minimal transient frosted
 * percentage pill that appears only during active touch dragging and fades out smoothly.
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

    fun beginBrightnessGesture() {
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
        syncVolumeFromSystemIfNeeded()
        showVolumePill()
    }

    fun adjustVolumeBy(deltaNorm: Float) {
        syncVolumeFromSystemIfNeeded()
        volumeNorm = (volumeNorm + deltaNorm).coerceIn(0f, MAX_VOLUME_NORM)
        applySystemVolumeAndBoost(volumeNorm)
        showVolumePill()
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
        hideImmediate()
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
            // Respect hardware volume button changes made outside the gesture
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
        binding.ivGestureIcon.setImageResource(R.drawable.ic_brightness)
        binding.ivGestureIcon.contentDescription = context.getString(R.string.cd_gesture_brightness)
        binding.tvGestureValue.text = context.getString(R.string.gesture_percent_value, pct)
        binding.gestureProgressBar.max = 100
        binding.gestureProgressBar.progress = pct
        binding.gestureProgressBar.progressTintList =
            android.content.res.ColorStateList.valueOf(0xFFFFFFFF.toInt())
        revealPill()
    }

    private fun showVolumePill() {
        val pct = (volumeNorm * 100f).roundToInt().coerceIn(0, 200)
        binding.ivGestureIcon.setImageResource(
            if (pct == 0) R.drawable.ic_volume_off else R.drawable.ic_volume_up
        )
        binding.ivGestureIcon.contentDescription = context.getString(R.string.cd_gesture_volume)
        binding.tvGestureValue.text = context.getString(R.string.gesture_percent_value, pct)
        binding.gestureProgressBar.max = 200
        binding.gestureProgressBar.progress = pct
        val tintColor = if (pct > 100) 0xFFFF3B30.toInt() else 0xFFFFFFFF.toInt()
        binding.gestureProgressBar.progressTintList =
            android.content.res.ColorStateList.valueOf(tintColor)
        revealPill()
    }

    private fun revealPill() {
        handler.removeCallbacks(hideRunnable)
        val root = binding.gestureHudRoot
        root.animate().cancel()
        if (!root.isVisible) {
            root.alpha = 0f
            root.isVisible = true
            root.animate().alpha(1f).setDuration(90L).start()
        } else {
            root.alpha = 1f
        }
    }

    private fun hidePillSmoothly() {
        val root = binding.gestureHudRoot
        if (!root.isVisible) return
        root.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                root.isVisible = false
                root.alpha = 1f
            }
            .start()
    }

    private fun hideImmediate() {
        val root = binding.gestureHudRoot
        root.animate().cancel()
        root.isVisible = false
        root.alpha = 1f
    }

    companion object {
        private const val MIN_BRIGHTNESS = 0.01f
        private const val MAX_BRIGHTNESS = 1.0f
        private const val MAX_VOLUME_NORM = 2.0f
        private const val MAX_BOOST_MB = 950
        private const val AUTO_HIDE_MS = 650L
    }
}
