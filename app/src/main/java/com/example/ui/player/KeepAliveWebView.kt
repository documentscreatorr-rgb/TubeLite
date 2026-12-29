package com.example.ui.player

import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.webkit.WebView

/**
 * WebView subclass that keeps Chromium's media renderer active while playing in Mini-Player
 * or System PiP, preventing C++-level WebContentsImpl::WasHidden() pauses on focus/window changes.
 */
class KeepAliveWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : WebView(context, attrs, defStyleAttr) {

    var keepPlayingInBackground: Boolean = false
        private set

    fun setKeepPlayingInBackground(enabled: Boolean) {
        if (keepPlayingInBackground == enabled) return
        keepPlayingInBackground = enabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching {
                if (enabled) {
                    setRendererPriorityPolicy(RENDERER_PRIORITY_IMPORTANT, false)
                } else {
                    setRendererPriorityPolicy(RENDERER_PRIORITY_BOUND, true)
                }
            }
        }
        if (enabled) {
            runCatching { super.onWindowVisibilityChanged(View.VISIBLE) }
            onResume()
        }
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        if (keepPlayingInBackground && visibility != View.VISIBLE) {
            super.onWindowVisibilityChanged(View.VISIBLE)
            return
        }
        super.onWindowVisibilityChanged(visibility)
    }
}
