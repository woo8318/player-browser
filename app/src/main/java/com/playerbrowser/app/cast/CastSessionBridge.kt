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
import com.playerbrowser.app.network.DebugLog
import java.lang.ref.WeakReference

/** Outcome of an explicit "send this stream to the receiver now" request. */
enum class CastResult { LOADED, NO_SESSION, FAILED }

/** What to send, plus the header sets the phone relay may try upstream. */
data class CastSource(
    val url: String,
    val mime: String,
    val title: String,
    val headerSets: List<CastRelay.HeaderSet>
)

data class CastOutcome(
    val result: CastResult,
    val viaRelay: Boolean = false,
    val device: String? = null,
    val relayCode: String? = null
)

/** One toast line for an outcome; shared by the browser and the downloads list. */
fun castOutcomeMessage(outcome: CastOutcome, streamUrl: String): String = when (outcome.result) {
    CastResult.LOADED ->
        if (outcome.viaRelay) {
            "TV(${outcome.device ?: "Chromecast"})로 보냈어요 — 폰이 중계합니다"
        } else {
            val host = runCatching { Uri.parse(streamUrl).host }.getOrNull() ?: "?"
            "폰 중계를 못 열어 원본 주소로 TV 에 보냈어요 [relay:${outcome.relayCode ?: "?"}] ($host)"
        }
    CastResult.NO_SESSION -> "먼저 상단 Cast 버튼으로 기기를 연결해 주세요"
    CastResult.FAILED ->
        "Chromecast 전송에 실패했어요 [cast:noclient]" +
            (outcome.relayCode?.let { " [relay:$it]" } ?: "")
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

    companion object {
        private const val TAG = "Cast"
        private const val SLOW_NOTICE_MS = 1200L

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

        // Relay session of the latest load; null when it was sent directly.
        @Volatile private var latestRelayToken: String? = null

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
                when (prepared) {
                    is CastRelay.Prepared.Ready -> {
                        if (loadOnRemote(app, session, source, prepared.relayUrl, prepared.token)) {
                            CastRelayService.start(app, source.title)
                            onResult(CastOutcome(CastResult.LOADED, viaRelay = true, device = device))
                        } else {
                            CastRelayService.stop(app)
                            onResult(CastOutcome(CastResult.FAILED, device = device))
                        }
                    }
                    is CastRelay.Prepared.Failed -> {
                        DebugLog.w(TAG, "relay prepare failed [relay:${prepared.code}]")
                        val ok = loadOnRemote(app, session, source, source.url, null)
                        onResult(
                            CastOutcome(
                                if (ok) CastResult.LOADED else CastResult.FAILED,
                                viaRelay = false,
                                device = device,
                                relayCode = prepared.code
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
            latestRelayToken = null
        }

        private fun loadOnRemote(
            context: Context,
            session: CastSession,
            source: CastSource,
            loadUrl: String,
            relayToken: String?
        ): Boolean {
            val client = session.remoteMediaClient ?: run {
                DebugLog.w(TAG, "session has no remoteMediaClient")
                return false
            }
            val app = context.applicationContext
            latestRelayToken = relayToken
            val seq = ++loadSeq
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
                .build()
            // On a direct load the receiver fetches the URL itself, from its own
            // IP, with none of our cookies, Referer or User-Agent. A token- or
            // hotlink-protected CDN will answer it with 403 even though the
            // address is correct - the relay exists for exactly that.
            client.load(request).setResultCallback { result ->
                val status = result.status
                when {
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
                                loadOnRemote(app, it, source, source.url, null)
                            }
                        } else {
                            report(
                                app,
                                seq,
                                "TV 가 재생 요청을 거부했어요 [cast:load:${status.statusCode}:$detail] " +
                                    hintOf(detail)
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
            DebugLog.d(TAG, "load #$seq ${source.mime} on remote: $target")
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
                    report(
                        app,
                        loadSeq,
                        "TV 에서 재생 실패 [cast:error:$code]${relayNote()} " + hintOf(code)
                    )
                }

                override fun onStatusUpdated() {
                    // Until the receiver accepts the new load, an IDLE/ERROR status
                    // may still describe the previous media.
                    if (acceptedSeq != loadSeq) return
                    val status = client.mediaStatus ?: return
                    if (status.playerState == MediaStatus.PLAYER_STATE_IDLE &&
                        status.idleReason == MediaStatus.IDLE_REASON_ERROR
                    ) {
                        DebugLog.w(TAG, "receiver went idle with an error #$loadSeq")
                        report(app, loadSeq, "TV 에서 재생이 멈췄어요 [cast:idle:error]${relayNote()}")
                    }
                }
            })
        }

        // How far the TV got with the relay, appended to playback failure toasts.
        private fun relayNote(): String =
            latestRelayToken?.let { " [relay ${CastRelay.stats(it)}]" } ?: ""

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
