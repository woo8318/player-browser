package com.playerbrowser.app.cast.relay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManager
import com.google.android.gms.cast.framework.SessionManagerListener
import com.playerbrowser.app.MainActivity
import com.playerbrowser.app.cast.CastSessionBridge
import com.playerbrowser.app.network.DebugLog

/**
 * Keeps the process, CPU and Wi-Fi awake while the TV is downloading through the
 * phone. Stops itself once the Cast session is gone or nothing has played for a
 * while.
 */
@UnstableApi
class CastRelayService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var sessionManager: SessionManager? = null
    private var startedAt = 0L
    private var disconnectedTicks = 0

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {}
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) =
            CastSessionBridge.rewatch(applicationContext, session)
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionEnded(session: CastSession, error: Int) = shutDown()
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    private val watchdog = object : Runnable {
        override fun run() {
            wakeLock?.acquire(WAKE_LOCK_MS)
            val session = currentSession()
            val connected = session?.isConnected == true
            disconnectedTicks = if (connected) 0 else disconnectedTicks + 1
            val idleSince = maxOf(CastRelay.lastRequestAt(), startedAt)
            val idle = connected &&
                session?.remoteMediaClient?.hasMediaSession() != true &&
                System.currentTimeMillis() - idleSince > IDLE_LIMIT_MS
            if (disconnectedTicks >= 2 || idle) {
                DebugLog.d(TAG, "relay service idle, stopping (connected=$connected)")
                shutDown()
            } else {
                handler.postDelayed(this, WATCH_INTERVAL_MS)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startedAt = System.currentTimeMillis()
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "TV 중계", NotificationManager.IMPORTANCE_LOW)
        )
        runCatching {
            val power = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_MS)
            }
        }.onFailure { DebugLog.w(TAG, "wake lock failed: ${it.message}") }
        runCatching {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val lock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, LOCK_TAG)
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
        }.onFailure { DebugLog.w(TAG, "wifi lock failed: ${it.message}") }
        runCatching {
            val manager = CastContext.getSharedInstance(applicationContext).sessionManager
            manager.addSessionManagerListener(listener, CastSession::class.java)
            sessionManager = manager
        }
        handler.postDelayed(watchdog, WATCH_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Whatever the action, go foreground first: the 5 second rule.
        val foreground = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                buildNotification(intent?.getStringExtra(EXTRA_TITLE)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        }.onFailure { DebugLog.w(TAG, "startForeground failed: ${it.message}") }.isSuccess
        startPending = false
        if (intent?.action == ACTION_STOP) {
            CastSessionBridge.abandonLoad()
            runCatching { currentSession()?.remoteMediaClient?.stop() }
            shutDown()
        } else if (stopRequested || !foreground) {
            // stop() arrived before this service could go foreground.
            stopRequested = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(watchdog)
        runCatching {
            sessionManager?.removeSessionManagerListener(listener, CastSession::class.java)
        }
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        CastRelay.stop()
        super.onDestroy()
    }

    private fun shutDown() {
        CastRelay.stop()
        stopSelf()
    }

    private fun currentSession(): CastSession? =
        runCatching { sessionManager?.currentCastSession }.getOrNull()

    private fun buildNotification(title: String?): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, CastRelayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("TV로 중계 중")
            .setContentText(title?.takeIf { it.isNotBlank() } ?: "영상")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "중계 중지", stopIntent)
            .build()
    }

    companion object {
        private const val TAG = "CastRelay"
        private const val CHANNEL_ID = "cast_relay"
        private const val NOTIFICATION_ID = 4802
        private const val ACTION_STOP = "com.playerbrowser.app.cast.relay.STOP"
        private const val EXTRA_TITLE = "title"
        private const val LOCK_TAG = "playerbrowser:castrelay"
        private const val WAKE_LOCK_MS = 10 * 60_000L
        private const val WATCH_INTERVAL_MS = 60_000L
        private const val IDLE_LIMIT_MS = 5 * 60_000L

        // Stopping a service between startForegroundService() and its
        // startForeground() call crashes the app, so such a stop is deferred.
        @Volatile private var startPending = false
        @Volatile private var stopRequested = false

        fun start(context: Context, title: String) {
            stopRequested = false
            startPending = true
            // Android 12+ may refuse from the background. The relay keeps working
            // without the service for as long as the process lives.
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, CastRelayService::class.java).putExtra(EXTRA_TITLE, title)
                )
            }.onFailure {
                startPending = false
                DebugLog.w(TAG, "relay service start failed: ${it.message}")
            }
        }

        fun stop(context: Context) {
            runCatching { CastRelay.stop() }
            if (startPending) {
                stopRequested = true
                return
            }
            runCatching {
                context.stopService(Intent(context, CastRelayService::class.java))
            }
        }
    }
}
