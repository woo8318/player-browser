package com.playerbrowser.app.web

import android.content.Context
import android.webkit.JavascriptInterface
import com.playerbrowser.app.data.UsageFeature
import com.playerbrowser.app.data.UsageStats
import com.playerbrowser.app.data.WatchProgressStore
import com.playerbrowser.app.network.ResumeSwitch

/**
 * `window.PBResume` — bridge between [com.playerbrowser.app.assets video_gestures.js]
 * and [WatchProgressStore]. One instance per WebView; the owning [android.webkit.WebViewClient]
 * keeps [currentUrl] in sync so positions are keyed by the page the user is on
 * (not by an iframe / blob src that changes every load).
 *
 * All methods run on the JS-bridge (binder) thread, so the store is synchronized
 * and [currentUrl] is volatile.
 */
class ResumeBridge(context: Context) {
    private val store = WatchProgressStore.get(context)

    @Volatile
    var currentUrl: String? = null

    // The last position this page saved. A paused video reports the same one again
    // when the page is hidden or left; by then the TV (or the phone player) may
    // have moved the shared position on, and the repeat would put it back.
    @Volatile
    private var lastSaved: Pair<String, Double>? = null

    @JavascriptInterface
    fun save(positionSec: Double, durationSec: Double, title: String) {
        if (!ResumeSwitch.enabled) return
        val url = currentUrl ?: return
        val report = url to positionSec
        if (report == lastSaved) return
        lastSaved = report
        store.save(url, positionSec, durationSec, title)
    }

    // Usage record (v1.3.111): the page decides how often it calls load(), so
    // a page is counted once, not per call.
    @Volatile
    private var countedUrl: String? = null

    /** Saved position in seconds for the current page, or -1 if none / disabled. */
    @JavascriptInterface
    fun load(): Double {
        if (!ResumeSwitch.enabled) return -1.0
        val url = currentUrl ?: return -1.0
        val position = store.position(url)
        if (position > 0 && url != countedUrl) {
            countedUrl = url
            UsageStats.hit(UsageFeature.AUTO_RESUME_WEB)
        }
        return position
    }

    @JavascriptInterface
    fun clear() {
        val url = currentUrl ?: return
        lastSaved = null
        store.delete(url)
    }
}
