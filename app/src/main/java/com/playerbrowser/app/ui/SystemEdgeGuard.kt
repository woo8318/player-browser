package com.playerbrowser.app.ui

import android.os.Build
import android.view.View
import kotlin.math.max

/**
 * "Did this touch start on a system edge?" — one rule for both gesture layers
 * that sit over an immersive video: [GestureCapturingFrame] (the WebView's
 * native fullscreen) and the native player's touch layer.
 *
 * A gesture that begins on an edge belongs to the system (pulling down the
 * status bar, back, home). In immersive mode that swipe is delivered to the
 * app as well, so without this check it changes brightness / volume on its
 * way down (v1.3.92).
 *
 * Fixed floors, plus the device's own gesture regions where it reports them
 * (API 29+; the side insets follow the user's back-gesture sensitivity). The
 * floors must stay above zero — the insets alone are 0 on some devices while
 * the bars are hidden.
 */
internal object SystemEdgeGuard {

    private const val TOP_BOTTOM_DP = 48f
    private const val SIDE_DP = 24f

    /** [x] / [y] are in [view]'s own coordinates. */
    fun startsAtEdge(view: View, x: Float, y: Float): Boolean {
        val density = view.resources.displayMetrics.density
        var top = TOP_BOTTOM_DP * density
        var bottom = TOP_BOTTOM_DP * density
        var left = SIDE_DP * density
        var right = SIDE_DP * density
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            view.rootWindowInsets?.systemGestureInsets?.let { g ->
                top = max(top, g.top.toFloat())
                bottom = max(bottom, g.bottom.toFloat())
                left = max(left, g.left.toFloat())
                right = max(right, g.right.toFloat())
            }
        }
        return y < top || y > view.height - bottom || x < left || x > view.width - right
    }
}
