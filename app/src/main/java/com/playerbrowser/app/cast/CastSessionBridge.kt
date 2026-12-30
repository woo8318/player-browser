package com.playerbrowser.app.cast

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.MediaError
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.playerbrowser.app.cast.relay.CastRelay
import com.playerbrowser.app.cast.relay.CastRelayService
import com.playerbrowser.app.data.WatchProgressStore
import com.playerbrowser.app.network.DebugLog
import com.playerbrowser.app.network.ResumeSwitch
import java.lang.ref.WeakReference
import java.util.Locale

/** Outcome of an explicit "send this stream to the receiver now" request. */
enum class CastResult { LOADED, NO_SESSION, FAILED }

/** What to send, plus the header sets the phone relay may try upstream. */
data class CastSource(
    val url: String,
    val mime: String,
    val title: String,
    val headerSets: List<CastRelay.HeaderSet>,
    /**
     * Page address the watch position is kept under - the key the phone player
     * and the page's own video use, so all three share one position. Null: the
     * TV starts from the beginning and nothing is remembered.
     */
    val resumeKey: String? = null
)

data class CastOutcome(
    val result: CastResult,
    val viaRelay: Boolean = false,
    val device: String? = null,
    val relayCode: String? = null,
    /** Where the TV was told to start, in seconds; 0 = from the beginning. */
    val resumeSec: Double = 0.0
)

/** One toast line for an outcome; shared by the browser and the downloads list. */
fun castOutcomeMessage(outcome: CastOutcome, streamUrl: String): String = when (outcome.result) {
    CastResult.LOADED ->
        if (outcome.viaRelay) {
            val resume = if (outcome.resumeSec > 0) {
                " · ${clockOf(outcome.resumeSec)}부터 이어봅니다"
            } else {
                ""
            }
            "TV(${outcome.device ?: "Chromecast"})로 보냈어요 — 폰이 중계합니다$resume"
        } else {
            val host = runCatching { Uri.parse(streamUrl).host }.getOrNull() ?: "?"
            "폰 중계를 못 열어 원본 주소로 TV 에 보냈어요 [relay:${outcome.relayCode ?: "?"}] ($host)"
        }
    CastResult.NO_SESSION -> "먼저 상단 Cast 버튼으로 기기를 연결해 주세요"
    CastResult.FAILED ->
        "Chromecast 전송에 실패했어요 [cast:noclient]" +
            (outcome.relayCode?.let { " [relay:$it]" } ?: "")
}

private fun clockOf(seconds: Double): String {
    val total = seconds.toLong()
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val secs = total % 60
    return if (hours > 0) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, secs)
    } else {
        String.format(Locale.US, "%d:%02d", minutes, secs)
    }
}

/**
 * Follows the Cast framework's session lifecycle for the activity and owns the
 * remote loads ([castNow]).
 *
 * Nothing is loaded from here on its own: connecting calls [onConnected] (the
 * browser screen then sends whatever it has already captured), a resumed session
 * is left alone so it does not overwrite what is playing, and an ended session
 * stops the phone relay.
 *
 * Owns no UI — host activity calls [attach]/[detach] in onResume/onPause.
 */
class CastSessionBridge(private val context: Context) {
    private val tag = "Cast"
    private val castContext: CastContext? = runCatching {
        CastContext.getSharedInstance(context)
    }.getOrNull()

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            DebugLog.d(tag, "session started")
            val handler = onConnected
            if (handler != null) {
                handler()
            } else {
                Toast.makeText(
                    context,
                    "TV 연결됨 — 이제 ▶ 재생을 누르면 TV 로 갑니다",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) {
            DebugLog.d(tag, "session resumed")
            rewatch(context, session)
        }
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            DebugLog.w(tag, "session start failed code=$error")
            Toast.makeText(context, "Cast 연결 실패 (코드 $error)", Toast.LENGTH_SHORT).show()
        }
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionEnded(session: CastSession, error: Int) {
            CastRelayService.stop(context.applicationContext)
        }
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    fun attach() {
        castContext?.sessionManager
            ?.addSessionManagerListener(listener, CastSession::class.java)
    }

    fun detach() {
        castContext?.sessionManager
            ?.removeSessionManagerListener(listener, CastSession::class.java)
    }

    // What the latest load sent, kept so a failure reported long after the call
    // can still be answered (resend, remember the position).
    private class ActiveLoad(
        val seq: Int,
        val source: CastSource,
        val loadUrl: String,
        /** Relay session of this load; null when it was sent directly. */
        val relayToken: String?,
        val resumeSec: Double,
        /** A direct resend after the relay failed: nothing is left to fall back to. */
        val relayFailed: Boolean
    )

    companion object {
        private const val TAG = "Cast"
        private const val SLOW_NOTICE_MS = 1200L

        // How long a "the TV never reached the phone" verdict waits before acting.
        private const val UNREACHED_CONFIRM_MS = 2000L

        // How many times that check runs while the TV still claims to be loading.
        private const val UNREACHED_MAX_CHECKS = 5
        private const val PROGRESS_PERIOD_MS = 10_000L

        // WatchProgressStore forgets an entry saved below this; see noteProgress.
        private const val MIN_PROGRESS_SEC = 10.0

        // Web Receiver: a load cut off by a newer one.
        private const val LOAD_INTERRUPTED = 904
        private const val TYPE_LOAD_CANCELLED = "LOAD_CANCELLED"

        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        /** Installed by the browser screen; called when a session starts. */
        @Volatile var onConnected: (() -> Unit)? = null

        // Every remote load gets a number. Each number is reported at most once
        // and only while it is still the latest load, so the load result and the
        // receiver's error message for one failure give one toast, not two.
        @Volatile private var loadSeq = 0
        @Volatile private var acceptedSeq = -1
        @Volatile private var reportedSeq = -1
        @Volatile private var watched: WeakReference<RemoteMediaClient>? = null

        // The latest load; null once it was abandoned.
        @Volatile private var active: ActiveLoad? = null

        // The load whose "never reached the phone" verdict is waiting to be confirmed.
        @Volatile private var pendingUnreachedSeq = -1

        /** Main thread only (Cast framework requirement). */
        fun isConnected(context: Context): Boolean = connectedSession(context) != null

        private fun connectedSession(context: Context): CastSession? = runCatching {
            CastContext.getSharedInstance(context.applicationContext)
                .sessionManager.currentCastSession
        }.getOrNull()?.takeIf { it.isConnected }

        /**
         * Push a stream to an already-connected receiver, through the phone relay
         * when it can be set up and by the original address otherwise.
         *
         * Without this there is no verb at all: the session listener only fires
         * when a session *starts*, so the one castable instant was the moment of
         * connecting - before any video had played, when the sniffer holds
         * nothing. Play the video afterwards and nothing ever re-triggers a load,
         * which is exactly how cast came to look permanently broken.
         *
         * Main thread only; [onResult] is called on the main thread.
         */
        fun castNow(context: Context, source: CastSource, onResult: (CastOutcome) -> Unit) {
            if (connectedSession(context) == null) {
                DebugLog.d(TAG, "cast requested but no connected session")
                onResult(CastOutcome(CastResult.NO_SESSION))
                return
            }
            val app = context.applicationContext
            val request = CastRelay.Request(source.url, source.mime, source.headerSets)
            // The probe is usually instant (a downloaded video answers from disk)
            // but a slow CDN can take seconds, and a silent button gets tapped
            // again. Say something only when it is actually slow.
            val slowNotice = Runnable {
                Toast.makeText(app, "TV로 보내는 중… (폰이 영상을 확인하고 있어요)", Toast.LENGTH_SHORT).show()
            }
            mainHandler.postDelayed(slowNotice, SLOW_NOTICE_MS)
            CastRelay.prepare(app, request) { prepared ->
                mainHandler.removeCallbacks(slowNotice)
                val session = connectedSession(app)
                if (session == null) {
                    CastRelayService.stop(app)
                    onResult(CastOutcome(CastResult.NO_SESSION))
                    return@prepare
                }
                val device = session.castDevice?.friendlyName
                val resumeSec = resumeSecFor(app, source)
                when (prepared) {
                    is CastRelay.Prepared.Ready -> {
                        val sent = loadOnRemote(
                            app, session, source, prepared.relayUrl, prepared.token, resumeSec
                        )
                        if (sent) {
                            CastRelayService.start(app, source.title)
                            onResult(
                                CastOutcome(
                                    CastResult.LOADED,
                                    viaRelay = true,
                                    device = device,
                                    resumeSec = resumeSec
                                )
                            )
                        } else {
                            CastRelayService.stop(app)
                            onResult(CastOutcome(CastResult.FAILED, device = device))
                        }
                    }
                    is CastRelay.Prepared.Failed -> {
                        DebugLog.w(TAG, "relay prepare failed [relay:${prepared.code}]")
                        val ok = loadOnRemote(app, session, source, source.url, null, resumeSec)
                        onResult(
                            CastOutcome(
                                if (ok) CastResult.LOADED else CastResult.FAILED,
                                viaRelay = false,
                                device = device,
                                relayCode = prepared.code,
                                resumeSec = if (ok) resumeSec else 0.0
                            )
                        )
                    }
                }
            }
        }

        /**
         * The user stopped the relay: a load still pending must neither be retried
         * with the original address nor reported. Main thread only.
         */
        fun abandonLoad() {
            loadSeq++
            active = null
        }

        /**
         * A session that comes back after a Wi-Fi drop has a new RemoteMediaClient,
         * without our callbacks: failures would go unreported and the position
         * unsaved for the rest of the video. Listens again, loads nothing.
         * Main thread only.
         */
        fun rewatch(context: Context, session: CastSession) {
            if (active == null) return
            session.remoteMediaClient?.let { watch(context.applicationContext, it) }
        }

        // Where the phone player (or the page's own video) left this page, so the
        // TV picks up there instead of at 0:00.
        private fun resumeSecFor(app: Context, source: CastSource): Double {
            val key = source.resumeKey ?: return 0.0
            if (!ResumeSwitch.enabled) return 0.0
            val saved = runCatching { WatchProgressStore.get(app).position(key) }.getOrDefault(-1.0)
            return if (saved.isFinite() && saved > 0) saved else 0.0
        }

        private fun loadOnRemote(
            context: Context,
            session: CastSession,
            source: CastSource,
            loadUrl: String,
            relayToken: String?,
            resumeSec: Double,
            relayFailed: Boolean = false
        ): Boolean {
            val client = session.remoteMediaClient ?: run {
                DebugLog.w(TAG, "session has no remoteMediaClient")
                return false
            }
            val app = context.applicationContext
            val seq = ++loadSeq
            active = ActiveLoad(seq, source, loadUrl, relayToken, resumeSec, relayFailed)
            watch(app, client)
            // A direct load has no more use for the relay.
            if (relayToken == null) CastRelayService.stop(app)
            val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
                if (source.title.isNotBlank()) putString(MediaMetadata.KEY_TITLE, source.title)
            }
            val media = MediaInfo.Builder(loadUrl)
                .setStreamType(MediaInfo.STREAM_TYPE_BUFFERED)
                .setContentType(source.mime)
                .setMetadata(metadata)
                .build()
            val request = MediaLoadRequestData.Builder()
                .setMediaInfo(media)
                .setAutoplay(true)
                .apply { if (resumeSec > 0) setCurrentTime((resumeSec * 1000).toLong()) }
                .build()
            // On a direct load the receiver fetches the URL itself, from its own
            // IP, with none of our cookies, Referer or User-Agent. A token- or
            // hotlink-protected CDN will answer it with 403 even though the
            // address is correct - the relay exists for exactly that.
            client.load(request).setResultCallback { result ->
                val status = result.status
                when {
                    // "Accepted" is not "fetched": a receiver acknowledges the load
                    // before it has asked for a single byte (v1.3.114: accepted,
                    // then idle with an error and no request at the relay). What
                    // happens to the media afterwards arrives through watch().
                    status.isSuccess -> {
                        acceptedSeq = seq
                        DebugLog.d(TAG, "receiver accepted load #$seq")
                    }
                    // A newer load took over; that one reports for itself.
                    status.statusCode == CastStatusCodes.REPLACED ->
                        DebugLog.d(TAG, "load #$seq replaced by a newer load")
                    else -> {
                        val detail = result.mediaError?.detailedErrorCode ?: -1
                        DebugLog.w(
                            TAG,
                            "receiver rejected load #$seq status=${status.statusCode} " +
                                "detailed=$detail ${status.statusMessage.orEmpty()}"
                        )
                        if (relayToken != null && seq == loadSeq) {
                            // Never worse than before the relay: fall back to the
                            // original address.
                            report(
                                app,
                                seq,
                                "TV 가 폰 중계를 못 받았어요 [relay:load:${status.statusCode}:$detail " +
                                    "${CastRelay.stats(relayToken)}] — 원본 주소로 다시 보냅니다"
                            )
                            connectedSession(app)?.let {
                                loadOnRemote(
                                    app, it, source, source.url, null, resumeSec, relayFailed = true
                                )
                            }
                        } else {
                            report(
                                app,
                                seq,
                                "TV 가 재생 요청을 거부했어요 [cast:load:${status.statusCode}:$detail] " +
                                    hintOf(detail) + reconnectHint()
                            )
                        }
                    }
                }
            }
            val target = if (relayToken != null) {
                "via relay ${runCatching { Uri.parse(source.url).host }.getOrNull()}"
            } else {
                loadUrl
            }
            val from = if (resumeSec > 0) " from ${resumeSec.toLong()}s" else ""
            DebugLog.d(TAG, "load #$seq ${source.mime} on remote$from: $target")
            return true
        }

        /**
         * Until v1.3.104 the load was fire-and-forget: whatever the receiver said
         * went nowhere, so "the TV shows nothing" came with no reason attached.
         * Its answer now comes back as a bracket code the user can read out -
         * they cannot send us logs.
         */
        private fun watch(app: Context, client: RemoteMediaClient) {
            if (watched?.get() === client) return
            watched = WeakReference(client)
            client.registerCallback(object : RemoteMediaClient.Callback() {
                override fun onMediaError(mediaError: MediaError) {
                    val code = mediaError.detailedErrorCode ?: -1
                    DebugLog.w(
                        TAG,
                        "receiver media error #$loadSeq type=${mediaError.type} " +
                            "detailed=$code reason=${mediaError.reason}"
                    )
                    // Before the latest load is accepted, an error is either that
                    // load failing - its result callback reports it - or the
                    // previous media being cut off by it (LOAD_INTERRUPTED 904 on
                    // a quick second cast), which must not be pinned on the new
                    // load nor use up its one toast.
                    if (acceptedSeq != loadSeq) return
                    // Receivers accept early, so the cut-off can also arrive after
                    // the acceptance. It is still the older load making way.
                    if (code == LOAD_INTERRUPTED || mediaError.type == TYPE_LOAD_CANCELLED) return
                    val ordinary = {
                        "TV 에서 재생 실패 [cast:error:$code]${relayNote()} " +
                            hintOf(code) + reconnectHint()
                    }
                    if (resendDirectIfUnreached(app, client, code.toString(), ordinary)) return
                    report(app, loadSeq, ordinary())
                }

                override fun onStatusUpdated() {
                    // Until the receiver accepts the new load, an IDLE/ERROR status
                    // may still describe the previous media.
                    if (acceptedSeq != loadSeq) return
                    val status = client.mediaStatus ?: return
                    if (status.playerState != MediaStatus.PLAYER_STATE_IDLE) return
                    when (status.idleReason) {
                        MediaStatus.IDLE_REASON_ERROR -> {
                            DebugLog.w(TAG, "receiver went idle with an error #$loadSeq")
                            val ordinary = {
                                "TV 에서 재생이 멈췄어요 [cast:idle:error]${relayNote()}${reconnectHint()}"
                            }
                            if (resendDirectIfUnreached(app, client, "idle", ordinary)) return
                            report(app, loadSeq, ordinary())
                        }
                        MediaStatus.IDLE_REASON_FINISHED -> forgetProgress(app, client)
                    }
                }
            })
            client.addProgressListener(
                RemoteMediaClient.ProgressListener { progressMs, durationMs ->
                    noteProgress(app, client, progressMs, durationMs)
                },
                PROGRESS_PERIOD_MS
            )
        }

        /**
         * The receiver accepted a relay load and then reported a failure without
         * having asked the phone for anything: to the TV the relay address was
         * unreachable. Because a load is accepted before it is fetched, this -
         * not a rejected load - is what an unreachable phone looks like, and it
         * gets the same answer as a rejection: the original address.
         *
         * Decided a moment later rather than at once. An error reported right
         * after the acceptance can belong to the media this load replaced, and a
         * load that is in fact starting will have reached the relay by then.
         *
         * True when the failure is being handled here (the caller reports nothing).
         */
        private fun resendDirectIfUnreached(
            app: Context,
            client: RemoteMediaClient,
            what: String,
            ordinary: () -> String
        ): Boolean {
            val load = active ?: return false
            val token = load.relayToken ?: return false
            if (load.seq != loadSeq) return false
            if (CastRelay.requests(token) != 0) return false
            if (pendingUnreachedSeq != load.seq) {
                pendingUnreachedSeq = load.seq
                mainHandler.postDelayed(
                    { confirmUnreached(app, client, load, token, what, ordinary, 1) },
                    UNREACHED_CONFIRM_MS
                )
            }
            return true
        }

        private fun confirmUnreached(
            app: Context,
            client: RemoteMediaClient,
            load: ActiveLoad,
            token: String,
            what: String,
            ordinary: () -> String,
            check: Int
        ) {
            // Superseded by a newer load, or abandoned ("중계 중지").
            if (active !== load || load.seq != loadSeq) return
            // Disconnected (or reconnected) meanwhile: this client says nothing
            // about the current session, which must not be loaded over.
            val session = connectedSession(app)
            if (session == null || session.remoteMediaClient !== client) {
                pendingUnreachedSeq = -1
                return
            }
            val status = client.mediaStatus
            val failed = status == null ||
                (status.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                    status.idleReason == MediaStatus.IDLE_REASON_ERROR)
            // An error was reported, yet the TV says it is loading and has asked
            // for nothing. Keep looking for a while: just leaving would mean no
            // toast at all if it stays like that.
            val stuck = !failed && isStarting(status) && CastRelay.requests(token) == 0
            if (stuck && check < UNREACHED_MAX_CHECKS) {
                mainHandler.postDelayed(
                    { confirmUnreached(app, client, load, token, what, ordinary, check + 1) },
                    UNREACHED_CONFIRM_MS
                )
                return
            }
            // Cleared so that a later failure of this same load is looked at again.
            pendingUnreachedSeq = -1
            if (!failed && !stuck) {
                DebugLog.d(TAG, "load #${load.seq} is alive after an error report - left alone")
                return
            }
            // It did get through after all (or the relay is gone and cannot say):
            // an ordinary playback failure.
            if (CastRelay.requests(token) != 0) {
                report(app, load.seq, ordinary())
                return
            }
            val stats = CastRelay.stats(token)
            DebugLog.w(TAG, "TV never reached the relay #${load.seq} ($what, $stats)")
            report(
                app,
                load.seq,
                "TV 가 폰 중계에 접속하지 못했어요 [relay:unreached:$what $stats] — 원본 주소로 다시 보냅니다"
            )
            loadOnRemote(
                app, session, load.source, load.source.url, null, load.resumeSec, relayFailed = true
            )
        }

        private fun isStarting(status: MediaStatus?): Boolean = when (status?.playerState) {
            MediaStatus.PLAYER_STATE_LOADING, MediaStatus.PLAYER_STATE_BUFFERING -> true
            MediaStatus.PLAYER_STATE_IDLE -> status.idleReason == MediaStatus.IDLE_REASON_NONE
            else -> false
        }

        /**
         * Remember where the TV is, under the same key the phone player uses, so
         * the next cast - or the phone - continues from there.
         */
        private fun noteProgress(
            app: Context,
            client: RemoteMediaClient,
            progressMs: Long,
            durationMs: Long
        ) {
            val load = active ?: return
            if (load.seq != loadSeq || acceptedSeq != load.seq) return
            val key = load.source.resumeKey ?: return
            if (!ResumeSwitch.enabled) return
            if (client.playerState != MediaStatus.PLAYER_STATE_PLAYING) return
            if (!isPlayingOurs(client, load)) return
            val position = progressMs / 1000.0
            // The store forgets an entry saved this early, and a receiver reports
            // 0 for a moment before it jumps to the start position: saving that
            // would wipe the very position it is about to resume from.
            if (position < MIN_PROGRESS_SEC) return
            val duration = if (durationMs > 0) durationMs / 1000.0 else 0.0
            runCatching {
                WatchProgressStore.get(app).save(key, position, duration, load.source.title)
            }
        }

        // Played to the end: the next cast starts over, like the phone player.
        private fun forgetProgress(app: Context, client: RemoteMediaClient) {
            val load = active ?: return
            if (load.seq != loadSeq) return
            val key = load.source.resumeKey ?: return
            // Deleting needs a positive match, unlike saving: the last 20 seconds
            // already drop the entry, so nothing is lost by being strict.
            if (client.mediaInfo?.contentId != load.loadUrl) return
            runCatching { WatchProgressStore.get(app).delete(key) }
        }

        // Another sender (or the TV's own remote) may have put something else on
        // the receiver. An absent media description is taken as ours.
        private fun isPlayingOurs(client: RemoteMediaClient, load: ActiveLoad): Boolean {
            val playing = client.mediaInfo?.contentId
            return playing == null || playing == load.loadUrl
        }

        // How far the TV got with the relay, appended to playback failure toasts.
        private fun relayNote(): String =
            active?.relayToken?.let { " [relay ${CastRelay.stats(it).ifEmpty { "stopped" }}]" } ?: ""

        // The relay failed and so did the original address: what is left is the
        // connection itself, and reconnecting is what cleared it in v1.3.114.
        private fun reconnectHint(): String =
            if (active?.relayFailed == true) " — Cast 연결을 끊었다 다시 연결해 보세요" else ""

        /**
         * Web Receiver detailed error codes, grouped by the stage that failed.
         * A few codes are named first because their range says the wrong thing:
         * 103/104 are what a 403 on a progressive file surfaces as, 316 is a
         * parse failure inside the network range, 905 is the generic load failure.
         */
        private fun hintOf(code: Int): String = when (code) {
            103, 104 -> "(TV 가 영상을 못 받아오거나 못 읽음)"
            316 -> "(영상 조각 해석 실패)"
            905 -> "(TV 가 영상을 불러오지 못함)"
            in 100..199 -> "(TV 가 영상 형식을 못 읽음)"
            in 200..299 -> "(DRM 보호 영상)"
            in 300..399 -> "(TV 가 영상 주소를 못 받아옴)"
            in 400..499 -> "(재생목록 해석 실패)"
            in 500..599 -> "(영상 조각 해석 실패)"
            else -> ""
        }

        private fun report(app: Context, seq: Int, message: String) {
            if (seq != loadSeq || seq == reportedSeq) return
            reportedSeq = seq
            mainHandler.post { Toast.makeText(app, message.trim(), Toast.LENGTH_LONG).show() }
        }
    }
}
