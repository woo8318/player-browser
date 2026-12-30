package com.playerbrowser.app.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerView
import com.playerbrowser.app.data.UsageFeature
import com.playerbrowser.app.data.UsageStats
import com.playerbrowser.app.ui.FullscreenGestureHud
import com.playerbrowser.app.ui.FullscreenGestureHud.Level
import com.playerbrowser.app.ui.FullscreenZoom
import com.playerbrowser.app.ui.SystemEdgeGuard
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Touch layer of the native player (v1.3.116): everything a touch on the
 * picture does in [VideoPlayerActivity].
 *
 *   tap                   → show / hide the controls
 *   double tap            → ∓10s on the left / right 40%, play-pause in the middle
 *   one finger sideways   → one ±10s step per swipe
 *   one finger up / down  → brightness (left half) / volume (right half)
 *   two fingers           → pinch zoom, and pan while zoomed
 *
 * The same set the WebView's native fullscreen offers, minus the two-finger
 * video switch (there is nothing to switch to here). Feedback is the same
 * [FullscreenGestureHud].
 *
 * One deliberate difference: zooming does not take the one-finger gestures
 * away. In the WebView fullscreen one finger pans a zoomed picture; here a
 * film is watched zoomed to fill the screen from start to end, and swipe /
 * brightness / volume going dead for all of it would be the very complaint
 * this view was written to fix. Panning is two fingers, as in MX Player.
 *
 * The view lives in PlayerView's overlay frame, which Media3 lays out BELOW
 * its controller, and that z-order is the hit test: a touch that lands on a
 * control (a button, the scrubber) is consumed by the controller and never
 * arrives here; every other touch falls through to this view, because the
 * controller's dimmed background takes no touches at all. So this view sees
 * taps while the controls are up as well and has to hide them itself —
 * v1.3.115 only ever called showController(), which merely re-armed the
 * timeout on the second tap.
 */
@UnstableApi
internal class PlayerGestureView(
    context: Context,
    private val playerView: PlayerView,
    private val hud: FullscreenGestureHud,
    private val player: () -> Player?
) : View(context) {

    private val density = resources.displayMetrics.density
    private val swipeThresholdPx = SWIPE_DP * density
    private val levelThresholdPx = LEVEL_DP * density
    private val scrubberMarginPx = SCRUBBER_MARGIN_DP * density

    private val audioManager: AudioManager? by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    }
    private val maxVolume: Int by lazy {
        audioManager?.getStreamMaxVolume(AudioManager.STREAM_MUSIC) ?: 0
    }

    // Nothing here uses a long press, and with it enabled a tap held a little
    // too long would be dropped instead of toggling the controls.
    private val detector = GestureDetector(context, TapListener()).apply {
        setIsLongpressEnabled(false)
    }

    // A View transform on the picture, like the WebView fullscreen zoom. The
    // target is Media3's aspect-ratio frame rather than the surface inside it:
    // the frame is clipped only by PlayerView (the whole screen), so the zoomed
    // picture can grow into the black bars, whereas a surface scaled on its own
    // stays clipped to the frame it sits in.
    private val zoom = FullscreenZoom(
        slopPx = ZOOM_SLOP_DP * density,
        viewport = { playerView }
    ) { pictureFrame() }

    private var fromEdge = false
    private var startX = 0f
    private var startY = 0f
    private var maxPointers = 1
    private var tapsCancelled = false

    // This gesture has done its one discrete thing (a swipe step, a double
    // tap): whatever the finger does next is ignored until it lifts.
    private var spent = false

    private var level: Level? = null
    private var levelStart = 0f
    private var levelBaseY = 0f
    private var volumeSet = -1

    private var zoomedAtDown = false
    private var zoomGesture = false
    private var shownZoomPct = -1

    private var scrubber: View? = null
    private val selfAt = IntArray(2)
    private val otherAt = IntArray(2)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> onDown(event)
            MotionEvent.ACTION_POINTER_DOWN -> onPointerDown(event)
            // The lifted finger still shows in this event; the next MOVE
            // re-takes the baseline from the fingers that remain.
            MotionEvent.ACTION_POINTER_UP -> zoom.pointersChanged()
            MotionEvent.ACTION_MOVE -> onMove(event)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onEnd(event)
        }
        return true
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // Rotation changes the picture's size — keep the pan inside the new bounds.
        if (changed) zoom.reclamp()
    }

    private fun onDown(ev: MotionEvent) {
        endLevel()
        // A gesture that began on a system edge belongs to the system; only a
        // tap is ours (see onMove).
        fromEdge = SystemEdgeGuard.startsAtEdge(this, ev.x, ev.y)
        startX = ev.x
        startY = ev.y
        maxPointers = 1
        tapsCancelled = false
        spent = false
        zoomGesture = false
        zoomedAtDown = zoom.isZoomed
        zoom.beginGesture()
        // Last: a double tap is reported from inside this call and marks the
        // gesture spent.
        detector.onTouchEvent(ev)
    }

    private fun onPointerDown(ev: MotionEvent) {
        if (ev.pointerCount > maxPointers) maxPointers = ev.pointerCount
        // Two fingers are never a tap and never brightness / volume.
        cancelTaps(ev)
        endLevel()
        if (fromEdge) return
        // Take the new finger into the zoom's baseline (spread and focal
        // point), so adding it doesn't read as a sudden pinch.
        zoom.pointersChanged()
        if (!spent) feedZoom(ev, immediate = false)
    }

    private fun onMove(ev: MotionEvent) {
        if (fromEdge) {
            feedTaps(ev)
            return
        }
        val dx = ev.x - startX
        val dy = ev.y - startY
        when {
            maxPointers >= 2 -> onMultiTouchMove(ev)
            spent -> Unit
            level != null -> applyLevel(ev)
            abs(dx) > swipeThresholdPx && abs(dx) > abs(dy) -> onSwipe(ev, dx)
            abs(dy) > levelThresholdPx && abs(dy) > abs(dx) -> {
                engageLevel(ev)
                applyLevel(ev)
            }
            else -> feedTaps(ev)
        }
    }

    private fun onEnd(ev: MotionEvent) {
        endLevel()
        if (zoomGesture) finishZoomGesture()
        // A plain tap completes here. After any gesture the detector was
        // cancelled already and this does nothing.
        feedTaps(ev)
    }

    // --- taps -----------------------------------------------------------------

    private fun feedTaps(ev: MotionEvent) {
        if (!tapsCancelled) detector.onTouchEvent(ev)
    }

    // Once a drag or a second finger takes the gesture, the detector must not
    // report it as a tap as well.
    private fun cancelTaps(ev: MotionEvent) {
        if (tapsCancelled) return
        tapsCancelled = true
        val cancel = MotionEvent.obtain(
            ev.downTime,
            ev.eventTime,
            MotionEvent.ACTION_CANCEL,
            ev.x,
            ev.y,
            ev.metaState
        )
        detector.onTouchEvent(cancel)
        cancel.recycle()
    }

    private inner class TapListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            toggleController()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            // The second tap has done its thing: a drag that follows it is
            // neither a swipe step nor a level drag.
            spent = true
            val rel = e.x / width.coerceAtLeast(1)
            when {
                rel < DOUBLE_TAP_SIDE -> seekBy(-SEEK_MS, UsageFeature.PLAYER_TAP_SEEK)
                rel > 1f - DOUBLE_TAP_SIDE -> seekBy(SEEK_MS, UsageFeature.PLAYER_TAP_SEEK)
                else -> togglePlayback()
            }
            return true
        }
    }

    // What PlayerView's own click does; this view pre-empts that click by
    // consuming the touch, so it has to do both halves itself.
    private fun toggleController() {
        if (playerView.isControllerFullyVisible) {
            playerView.hideController()
        } else {
            playerView.showController()
        }
    }

    private fun togglePlayback() {
        val p = player() ?: return
        UsageStats.hit(UsageFeature.PLAYER_TAP_PAUSE)
        // The decision the controller's own button makes — it also covers
        // "buffering" and "ended", where isPlaying alone says the wrong thing.
        val willPlay = Util.shouldShowPlayButton(p)
        Util.handlePlayPauseButtonAction(p)
        hud.showMessage(if (willPlay) "재생" else "일시정지")
    }

    private fun seekBy(deltaMs: Long, feature: UsageFeature) {
        val p = player() ?: return
        UsageStats.hit(feature)
        val wanted = (p.currentPosition + deltaMs).coerceAtLeast(0L)
        // Unknown while the stream is still loading (a negative "unset").
        val duration = p.duration
        p.seekTo(if (duration > 0) wanted.coerceAtMost(duration) else wanted)
        val seconds = SEEK_MS / 1000
        hud.showMessage(if (deltaMs > 0) "⏩ ${seconds}초" else "⏪ ${seconds}초")
    }

    // --- one-finger drags -----------------------------------------------------

    // One discrete step per swipe, like the WebView fullscreen: a second swipe
    // is a second step.
    private fun onSwipe(ev: MotionEvent, dx: Float) {
        spent = true
        cancelTaps(ev)
        // Missing the scrubber by a few pixels must not become a 10s jump.
        if (startedOverScrubber()) return
        seekBy(if (dx > 0) SEEK_MS else -SEEK_MS, UsageFeature.PLAYER_SWIPE_SEEK)
    }

    // While the controls are up, the strip from just above the scrubber down
    // to the bottom edge is the controller's: no swipe step starts there.
    // (Touches ON the scrubber never reach this view in the first place.)
    private fun startedOverScrubber(): Boolean {
        if (!playerView.isControllerFullyVisible) return false
        val bar = scrubber ?: findScrubber(playerView)?.also { scrubber = it } ?: return false
        if (!bar.isShown) return false
        bar.getLocationOnScreen(otherAt)
        getLocationOnScreen(selfAt)
        return startY >= otherAt[1] - selfAt[1] - scrubberMarginPx
    }

    // By type rather than by resource id: Media3's ids live in its own R class.
    private fun findScrubber(view: View): View? {
        if (view is DefaultTimeBar) return view
        if (view !is ViewGroup) return null
        for (i in 0 until view.childCount) {
            val found = findScrubber(view.getChildAt(i))
            if (found != null) return found
        }
        return null
    }

    private fun engageLevel(ev: MotionEvent) {
        val mode = if (startX < width / 2f) Level.Brightness else Level.Volume
        level = mode
        cancelTaps(ev)
        // Once per gesture, not per move event.
        UsageStats.hit(
            if (mode == Level.Volume) UsageFeature.PLAYER_VOLUME else UsageFeature.PLAYER_BRIGHTNESS
        )
        // Measured from here rather than from the touch-down point, so the
        // level doesn't jump by the threshold distance the moment it engages.
        levelBaseY = ev.y
        levelStart = when (mode) {
            Level.Volume -> currentVolumeIndex().toFloat()
            Level.Brightness -> currentBrightnessRatio()
        }
        volumeSet = -1
    }

    private fun applyLevel(ev: MotionEvent) {
        val mode = level ?: return
        // Y grows downward — invert so dragging up increases. The full height
        // of the view is the full range.
        val delta = (levelBaseY - ev.y) / height.coerceAtLeast(1)
        when (mode) {
            Level.Volume -> {
                val max = maxVolume
                if (max <= 0) return
                val index = (levelStart + delta * max).coerceIn(0f, max.toFloat())
                setVolume(index.toInt())
                hud.showLevel(Level.Volume, index / max)
            }
            Level.Brightness -> {
                val ratio = (levelStart + delta).coerceIn(0f, 1f)
                applyBrightness(ratio)
                hud.showLevel(Level.Brightness, ratio)
            }
        }
    }

    private fun endLevel() {
        if (level == null) return
        level = null
        hud.hide()
    }

    // Only when the step actually changes — a drag reports dozens of moves per
    // step. Guarded: a volume change refused by the system (Do Not Disturb on
    // some devices) must not take the player down from a touch handler.
    private fun setVolume(index: Int) {
        if (index == volumeSet) return
        volumeSet = index
        runCatching { audioManager?.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0) }
    }

    private fun currentVolumeIndex(): Int =
        runCatching { audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) }.getOrNull() ?: 0

    private fun currentBrightnessRatio(): Float {
        val window = (context as? Activity)?.window ?: return DEFAULT_BRIGHTNESS
        val current = window.attributes.screenBrightness
        if (current in 0f..1f) return current
        // No override yet (-1): start from the system's own level.
        return runCatching {
            Settings.System.getInt(
                context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS
            ) / SYSTEM_BRIGHTNESS_MAX
        }.getOrDefault(DEFAULT_BRIGHTNESS).coerceIn(0f, 1f)
    }

    private fun applyBrightness(ratio: Float) {
        val window = (context as? Activity)?.window ?: return
        val lp = window.attributes
        lp.screenBrightness = ratio
        window.attributes = lp
    }

    // --- zoom -----------------------------------------------------------------

    private fun pictureFrame(): View? = playerView.videoSurfaceView?.parent as? View

    private fun onMultiTouchMove(ev: MotionEvent) {
        // A changing finger spread is a pinch. Already zoomed → two fingers
        // always mean zoom / pan (FullscreenZoom moves the picture with the
        // midpoint of the fingers), with no spread threshold to cross first.
        if (spent || !feedZoom(ev, immediate = zoomedAtDown)) return
        if (!zoomGesture) {
            zoomGesture = true
            UsageStats.hit(UsageFeature.PLAYER_ZOOM)
        }
        showZoomLevel()
    }

    // FullscreenZoom works in the coordinates of the target's parent (it reads
    // the target's left / top). That parent is PlayerView and this view fills
    // it, so the offset is normally zero — measured anyway, in case a layout
    // ever puts padding between the two.
    private fun feedZoom(ev: MotionEvent, immediate: Boolean): Boolean {
        val host = pictureFrame()?.parent as? View ?: return false
        host.getLocationOnScreen(otherAt)
        getLocationOnScreen(selfAt)
        val offsetX = (selfAt[0] - otherAt[0]).toFloat()
        val offsetY = (selfAt[1] - otherAt[1]).toFloat()
        if (offsetX == 0f && offsetY == 0f) return zoom.onMultiTouchMove(ev, immediate)
        val local = MotionEvent.obtain(ev)
        local.offsetLocation(offsetX, offsetY)
        return try {
            zoom.onMultiTouchMove(local, immediate)
        } finally {
            local.recycle()
        }
    }

    private fun showZoomLevel() {
        val pct = (zoom.scale * 100f).roundToInt()
        if (pct == shownZoomPct) return
        shownZoomPct = pct
        hud.showMessage("확대 $pct%")
    }

    // Pinching back in is the way out: a picture left barely zoomed snaps to
    // fit. (Double tap stays ±10s here, unlike the WebView fullscreen where it
    // resets the zoom — people watch a whole film zoomed and still want to skip.)
    private fun finishZoomGesture() {
        zoomGesture = false
        shownZoomPct = -1
        if (zoom.settle()) {
            hud.showMessage("원래 크기")
        } else {
            showZoomLevel()
        }
    }

    companion object {
        /** One seek step — also the controller's own ⏪ / ⏩ buttons. */
        const val SEEK_MS = 10_000L

        // Double tap: the outer 40% on each side seeks, the middle 20% pauses.
        private const val DOUBLE_TAP_SIDE = 0.4f
        private const val SWIPE_DP = 40f
        private const val LEVEL_DP = 24f
        // Finger-spread change that turns two fingers into a pinch.
        private const val ZOOM_SLOP_DP = 24f
        private const val SCRUBBER_MARGIN_DP = 16f
        private const val DEFAULT_BRIGHTNESS = 0.5f
        private const val SYSTEM_BRIGHTNESS_MAX = 255f
    }
}
