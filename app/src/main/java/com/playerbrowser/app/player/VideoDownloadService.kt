package com.playerbrowser.app.player

import android.app.Notification
import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Scheduler
import com.playerbrowser.app.R
import com.playerbrowser.app.network.DebugLog

/**
 * Foreground service that runs the video downloads owned by [DownloadCenter].
 *
 * Media3 requires downloads to live in a service so they survive the browser
 * screen going away mid-download, and Android requires that service to be
 * foreground with a visible notification (hence `dataSync` in the manifest).
 *
 * [getScheduler] returns null on purpose: a `PlatformScheduler` would let
 * downloads resume automatically after a reboot, but it needs RECEIVE_BOOT_COMPLETED
 * and a JobScheduler job. Not worth the extra permission — a download interrupted
 * by a reboot stays queued and resumes when the user next opens the list.
 *
 * The notification is hand-built rather than delegated to Media3's helper so this
 * file depends only on androidx.core, which the project already ships.
 *
 * A foreground service keeps the process alive, not the CPU or the Wi-Fi radio:
 * with the screen off both may sleep, requests stall, and a download that makes
 * no progress for long enough is marked failed. Media3 takes no locks for
 * downloads, so this service holds them for exactly as long as something is
 * being fetched. The wake lock is the part that counts; the Wi-Fi lock is
 * best-effort - from Android 14 the platform is documented to treat the
 * high-performance mode as the low-latency one, which is only active with the
 * screen on and the app in the foreground.
 */
@UnstableApi
class VideoDownloadService : DownloadService(
    FOREGROUND_NOTIFICATION_ID,
    UPDATE_INTERVAL_MS,
    CHANNEL_ID,
    R.string.download_channel_name,
    /* channelDescriptionResourceId = */ 0
) {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeArmedAt = 0L

    // getForegroundNotification stops being called once nothing is active - that
    // includes "queued, waiting for a network" - so the locks need their own cue
    // to let go, or the Wi-Fi lock would be held for as long as the wait lasts.
    private val idleListener = object : DownloadManager.Listener {
        override fun onIdle(downloadManager: DownloadManager) = releaseLocks()
    }

    override fun getDownloadManager(): DownloadManager = DownloadCenter.manager(this)

    override fun getScheduler(): Scheduler? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { DownloadCenter.manager(this).addListener(idleListener) }
    }

    override fun onDestroy() {
        runCatching { DownloadCenter.manager(this).removeListener(idleListener) }
        releaseLocks()
        super.onDestroy()
    }

    override fun getForegroundNotification(
        downloads: MutableList<Download>,
        notMetRequirements: Int
    ): Notification {
        val active = downloads.filter { it.state == Download.STATE_DOWNLOADING }
        // Called once a second while anything is active, which makes it the tick
        // that keeps the locks alive - and lets them go when the last one stops.
        if (active.isEmpty()) releaseLocks() else holdLocks()
        val percent = active
            .map { if (it.percentDownloaded.isFinite()) it.percentDownloaded.toInt() else 0 }
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.toInt()
            ?: 0
        // Length is unknown until the first response lands, and for HLS until the
        // playlist is parsed — show an indeterminate bar rather than a fake 0%.
        val indeterminate = active.isEmpty() ||
            active.any { !it.percentDownloaded.isFinite() || it.contentLength <= 0L }

        val text = when {
            active.isEmpty() && downloads.isNotEmpty() -> "대기 중 ${downloads.size}개"
            active.size > 1 -> "${active.size}개 내려받는 중"
            else -> active.firstOrNull()?.request?.uri?.lastPathSegment ?: "준비 중"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("영상 다운로드")
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .setProgress(100, percent, indeterminate)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    /**
     * Keep the CPU and Wi-Fi awake. The wake lock carries a timeout and is
     * re-armed from the notification tick, so a service that stops ticking for
     * any reason cannot keep the phone awake past [WAKE_LOCK_MS].
     */
    private fun holdLocks() {
        val now = SystemClock.elapsedRealtime()
        // Throttled whether or not the last attempt worked: a lock that cannot
        // be taken must not be retried (and logged) every second.
        if (wakeArmedAt != 0L && now - wakeArmedAt < WAKE_REARM_MS) return
        wakeArmedAt = now
        runCatching {
            val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG)
                .also { it.setReferenceCounted(false); wakeLock = it }
            lock.acquire(WAKE_LOCK_MS)
        }.onFailure { DebugLog.w(TAG, "wake lock failed: ${it.message}") }
        runCatching {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lock = wifiLock ?: wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, LOCK_TAG)
                .also { it.setReferenceCounted(false); wifiLock = it }
            if (!lock.isHeld) lock.acquire()
        }.onFailure { DebugLog.w(TAG, "wifi lock failed: ${it.message}") }
    }

    private fun releaseLocks() {
        // Zero means "not armed": the next active tick takes the locks at once.
        wakeArmedAt = 0L
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
    }

    companion object {
        private const val TAG = "Download"
        private const val FOREGROUND_NOTIFICATION_ID = 4801
        private const val UPDATE_INTERVAL_MS = 1000L
        private const val CHANNEL_ID = "video_downloads"
        private const val LOCK_TAG = "playerbrowser:download"
        private const val WAKE_LOCK_MS = 10 * 60_000L
        private const val WAKE_REARM_MS = 60_000L
    }
}
