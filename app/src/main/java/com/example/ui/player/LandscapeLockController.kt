package com.example.ui.player

import android.content.res.ColorStateList
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.ImageButton
import androidx.core.view.isVisible
import com.example.R

/**
 * Manages the right-side floating lock/unlock control and full-screen touch shield in landscape
 * playback. Tapping the video toggles the lock button visibility (appear on tap, hide on second
 * tap, or auto-hide after inactivity). When locked, taps on the shield toggle the lock icon so
 * the user can unlock at any time without accidental player or gesture touches.
 */
class LandscapeLockController(
    private val lockButton: ImageButton,
    private val lockShield: View,
    private val onLockChanged: (locked: Boolean) -> Unit
) {

    var isAvailable: Boolean = false
        private set

    var isLocked: Boolean = false
        private set

    var isButtonShowing: Boolean = false
        private set

    private var isControlsSynced: Boolean = false
    private val handler = Handler(Looper.getMainLooper())
    private val hideRunnable = Runnable { hideButtonSmoothly() }

    fun setup() {
        lockButton.setOnClickListener {
            if (!isAvailable && !isLocked) return@setOnClickListener
            val nextLocked = !isLocked
            setLocked(nextLocked)
            if (nextLocked) {
                showButtonTemporarily(LOCK_CONFIRM_HIDE_MS)
            } else if (isControlsSynced) {
                showButtonIndefinitely()
            } else {
                showButtonTemporarily(AUTO_HIDE_MS)
            }
        }

        lockShield.setOnClickListener {
            if (!isLocked) return@setOnClickListener
            toggleButtonVisibility()
        }

        updateButtonUi()
    }

    fun setAvailability(available: Boolean) {
        isAvailable = available
        if (!available) {
            isControlsSynced = false
            if (isLocked) {
                setLocked(false)
            }
            hideButtonImmediately()
        }
    }

    fun syncWithPlayerControls(controlsVisible: Boolean) {
        isControlsSynced = true
        if (!isAvailable || isLocked) return
        if (controlsVisible) {
            showButtonIndefinitely()
        } else {
            hideButtonSmoothly()
        }
    }

    fun toggleButtonVisibility() {
        if (!isAvailable && !isLocked) return
        if (isButtonShowing) {
            hideButtonSmoothly()
        } else {
            showButtonTemporarily(AUTO_HIDE_MS)
        }
    }

    fun showButtonIndefinitely() {
        if (!isAvailable && !isLocked) return
        handler.removeCallbacks(hideRunnable)
        isButtonShowing = true
        updateButtonUi()
        revealButton()
    }

    fun showButtonTemporarily(autoHideMs: Long = AUTO_HIDE_MS) {
        if (!isAvailable && !isLocked) return
        handler.removeCallbacks(hideRunnable)
        isButtonShowing = true
        updateButtonUi()
        revealButton()
        handler.postDelayed(hideRunnable, autoHideMs)
    }

    private fun revealButton() {
        lockButton.animate().setListener(null).withEndAction(null).cancel()
        if (!lockButton.isVisible) {
            lockButton.alpha = 0f
            lockButton.isVisible = true
            lockButton.animate()
                .alpha(1f)
                .setInterpolator(DecelerateInterpolator())
                .setDuration(140L)
                .start()
        } else {
            lockButton.alpha = 1f
        }
    }

    fun hideButtonSmoothly() {
        handler.removeCallbacks(hideRunnable)
        isButtonShowing = false
        if (!lockButton.isVisible) return
        lockButton.animate().setListener(null).withEndAction(null).cancel()
        lockButton.animate()
            .alpha(0f)
            .setDuration(180L)
            .withEndAction {
                if (!isButtonShowing) {
                    lockButton.isVisible = false
                    lockButton.alpha = 1f
                }
            }
            .start()
    }

    fun hideButtonImmediately() {
        handler.removeCallbacks(hideRunnable)
        isButtonShowing = false
        lockButton.animate().setListener(null).withEndAction(null).cancel()
        lockButton.isVisible = false
        lockButton.alpha = 1f
    }

    fun setLocked(locked: Boolean) {
        if (isLocked == locked) return
        isLocked = locked
        lockShield.isVisible = locked
        updateButtonUi()
        onLockChanged(locked)
    }

    fun release() {
        handler.removeCallbacks(hideRunnable)
        isControlsSynced = false
        if (isLocked) {
            isLocked = false
            lockShield.isVisible = false
        }
        hideButtonImmediately()
    }

    private fun updateButtonUi() {
        val ctx = lockButton.context
        if (isLocked) {
            lockButton.setImageResource(R.drawable.ic_lock)
            lockButton.imageTintList = ColorStateList.valueOf(0xFF38BDF8.toInt())
            lockButton.contentDescription = ctx.getString(R.string.cd_unlock_screen)
        } else {
            lockButton.setImageResource(R.drawable.ic_lock_open)
            lockButton.imageTintList = ColorStateList.valueOf(0xFFDCEBFF.toInt())
            lockButton.contentDescription = ctx.getString(R.string.cd_lock_screen)
        }
    }

    companion object {
        private const val AUTO_HIDE_MS = 3500L
        private const val LOCK_CONFIRM_HIDE_MS = 1500L
    }
}
