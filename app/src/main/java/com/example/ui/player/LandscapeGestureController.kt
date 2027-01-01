package com.example.ui.player

import android.content.Context
import android.content.res.ColorStateList
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import androidx.core.view.isVisible
import com.example.R
import com.example.databinding.LayoutVerticalGestureMeterBinding
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Handles invisible left-side brightness (1-100%) shown vertically on the left,
 * right-side 200% volume (0-200%) shown vertically on the right,
 * and reliable horizontal swipe-to-seek with an accurate live anchor and zero-stutter preview pill.
 */
class LandscapeGestureController(
    private val context: Context,
    private val window: Window,
    private val brightnessBinding: LayoutVerticalGestureMeterBinding,
    private val volumeBinding: LayoutVerticalGestureMeterBinding,
    private val seekPreviewPill: TextView? = null,
    private val audioSessionIdProvider: (() -> Int)? = null
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hideAllSmoothly() }
    private val hideSeekPillRunnable = Runnable { hideViewSmoothly(seekPreviewPill) }

    private var brightnessValue: Float = -1f
    private var volumeNorm: Float = -1f // 0.0f..1.0f = system volume; 1.0f..2.0f = LoudnessEnhancer boost
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var lastAudioSessionId: Int = -1
    private var lastAppliedStreamStep: Int = -1

    private var seekActive: Boolean = false
    private var seekAnchorReady: Boolean = false
    private var seekSessionCounter: Long = 0L
    private var activeSeekSessionId: Long = 0L
    private var seekAnchorSec: Int = 0
    private var seekDurationSec: Int = 0
    private var seekLastDxNorm: Float = 0f
    private var seekTargetSec: Int = 0
    private var hasSeekDeltaMoved: Boolean = false
    private var pendingCommitSessionId: Long = 0L
    private var pendingCommitDxNorm: Float = 0f

    fun beginBrightnessGesture() {
        cancelSeekState()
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
        cancelSeekState()
        syncVolumeFromSystemIfNeeded()
        showVolumeMeter()
    }

    fun adjustVolumeBy(deltaNorm: Float) {
        syncVolumeFromSystemIfNeeded()
        volumeNorm = (volumeNorm + deltaNorm).coerceIn(0f, MAX_VOLUME_NORM)
        applySystemVolumeAndBoost(volumeNorm)
        showVolumeMeter()
    }

    fun beginSeekGesture(cachedSec: Int, cachedDurationSec: Int, anchorIsLive: Boolean = false): Long {
        hideImmediate()
        seekSessionCounter += 1L
        activeSeekSessionId = seekSessionCounter
        seekActive = true
        seekAnchorReady = anchorIsLive
        seekAnchorSec = cachedSec.coerceAtLeast(0)
        seekDurationSec = cachedDurationSec.coerceAtLeast(0)
        seekLastDxNorm = 0f
        seekTargetSec = seekAnchorSec
        hasSeekDeltaMoved = false
        pendingCommitSessionId = 0L
        pendingCommitDxNorm = 0f
        return activeSeekSessionId
    }

    /**
     * Updates the seek anchor once live video time arrives from JS.
     * If user already released a fast swipe before the JS callback arrived, returns the target
     * so the host can commit that seek cleanly instead of discarding it or jumping to 0:00.
     */
    fun updateSeekAnchor(sessionId: Long, liveCurrentSec: Int, liveDurationSec: Int): Int? {
        if (sessionId != activeSeekSessionId) return null
        if (liveCurrentSec >= 0) {
            seekAnchorSec = liveCurrentSec
        }
        if (liveDurationSec > 0) {
            seekDurationSec = liveDurationSec
        }
        seekAnchorReady = true

        if (pendingCommitSessionId == sessionId) {
            seekLastDxNorm = pendingCommitDxNorm
            pendingCommitSessionId = 0L
            pendingCommitDxNorm = 0f
            val target = recomputeSeekTarget()
            val delta = target - seekAnchorSec
            return if (abs(delta) >= 1) target else null
        }

        if (!seekActive) return null
        val target = recomputeSeekTarget()
        if (hasSeekDeltaMoved) {
            showSeekPreview(target, seekAnchorSec, seekDurationSec)
        }
        return null
    }

    fun adjustSeekBy(totalDxNorm: Float): Int? {
        if (!seekActive) return null
        seekLastDxNorm = totalDxNorm
        hasSeekDeltaMoved = true
        if (!seekAnchorReady) return null
        val target = recomputeSeekTarget()
        showSeekPreview(target, seekAnchorSec, seekDurationSec)
        return target
    }

    fun isAnchorReady(): Boolean = seekActive && seekAnchorReady

    fun getSeekAnchorSec(): Int = seekAnchorSec

    fun finishSeekGesture(commit: Boolean): Int? {
        val wasActive = seekActive
        val wasReady = seekAnchorReady
        val sessionId = activeSeekSessionId
        val delta = seekTargetSec - seekAnchorSec
        val target = seekTargetSec
        val lastDx = seekLastDxNorm
        seekActive = false

        handler.removeCallbacks(hideSeekPillRunnable)
        handler.postDelayed(hideSeekPillRunnable, if (commit) 550L else 120L)

        if (!commit || !wasActive) {
            pendingCommitSessionId = 0L
            pendingCommitDxNorm = 0f
            return null
        }
        if (!wasReady) {
            if (abs(lastDx) > 0.015f) {
                pendingCommitSessionId = sessionId
                pendingCommitDxNorm = lastDx
            }
            return null
        }
        return if (abs(delta) >= 1) target else null
    }

    private fun cancelSeekState() {
        seekActive = false
        seekAnchorReady = false
        pendingCommitSessionId = 0L
        pendingCommitDxNorm = 0f
        hideViewImmediate(seekPreviewPill)
    }

    private fun recomputeSeekTarget(): Int {
        val fullSweepSec = when {
            seekDurationSec in 1..60 -> maxOf(10f, seekDurationSec * 0.40f)
            seekDurationSec in 61..300 -> 24f
            seekDurationSec in 301..1200 -> 36f
            seekDurationSec > 1200 -> 45f
            else -> 20f
        }
        val rawDelta = (seekLastDxNorm * fullSweepSec).roundToInt()
        val maxSec = when {
            seekDurationSec > 4 -> seekDurationSec - 2
            seekDurationSec > 1 -> seekDurationSec - 1
            else -> (seekAnchorSec + 15).coerceAtLeast(15)
        }
        val target = (seekAnchorSec + rawDelta).coerceIn(0, maxSec)
        seekTargetSec = target
        return target
    }

    private fun showSeekPreview(targetSec: Int, anchorSec: Int, durationSec: Int) {
        val pill = seekPreviewPill ?: return
        val delta = targetSec - anchorSec
        if (delta == 0 && !pill.isVisible) return
        val deltaText = if (delta >= 0) {
            context.getString(R.string.gesture_seek_delta_plus, delta)
        } else {
            context.getString(R.string.gesture_seek_delta_minus, abs(delta))
        }
        val timeText = if (durationSec > 0) {
            context.getString(
                R.string.gesture_seek_time_pair,
                formatDuration(targetSec),
                formatDuration(durationSec)
            )
        } else {
            formatDuration(targetSec)
        }
        pill.text = context.getString(R.string.gesture_seek_pill_format, deltaText, timeText)
        handler.removeCallbacks(hideSeekPillRunnable)
        pill.animate().cancel()
        if (!pill.isVisible) {
            pill.alpha = 0f
            pill.scaleX = 0.94f
            pill.scaleY = 0.94f
            pill.isVisible = true
            pill.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setInterpolator(DecelerateInterpolator())
                .setDuration(100L)
                .start()
        } else {
            pill.alpha = 1f
            pill.scaleX = 1f
            pill.scaleY = 1f
        }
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
        handler.removeCallbacks(hideSeekPillRunnable)
        hideViewImmediate(brightnessBinding.verticalMeterRoot)
        hideViewImmediate(volumeBinding.verticalMeterRoot)
        hideViewImmediate(seekPreviewPill)
    }

    fun release() {
        cancelSeekState()
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(hideSeekPillRunnable)
        hideImmediate()
        runCatching {
            loudnessEnhancer?.enabled = false
            loudnessEnhancer?.release()
        }
        loudnessEnhancer = null
        lastAudioSessionId = -1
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
        val targetSessionId = audioSessionIdProvider?.invoke()?.takeIf { it > 0 } ?: 0
        runCatching {
            if (loudnessEnhancer != null && lastAudioSessionId != targetSessionId) {
                runCatching {
                    loudnessEnhancer?.enabled = false
                    loudnessEnhancer?.release()
                }
                loudnessEnhancer = null
            }
            val enhancer = loudnessEnhancer ?: LoudnessEnhancer(targetSessionId).also {
                loudnessEnhancer = it
                lastAudioSessionId = targetSessionId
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

    private fun hideViewSmoothly(root: View?) {
        if (root == null || !root.isVisible) return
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

    private fun hideViewImmediate(root: View?) {
        if (root == null) return
        root.animate().cancel()
        root.isVisible = false
        root.alpha = 1f
        root.scaleX = 1f
        root.scaleY = 1f
    }

    private fun formatDuration(sec: Int): String {
        val total = sec.coerceAtLeast(0)
        val hours = total / 3600
        val mins = (total % 3600) / 60
        val secs = total % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format(Locale.US, "%d:%02d", mins, secs)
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
