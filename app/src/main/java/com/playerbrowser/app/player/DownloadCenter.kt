package com.playerbrowser.app.player

import android.content.Context
import android.net.Uri
import android.webkit.CookieManager
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadHelper
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.offline.DownloaderFactory
import com.playerbrowser.app.network.DebugLog
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Offline video downloads — the answer to "playback keeps stalling on a weak
 * connection". A sniffed stream is fetched to app-private storage ahead of time;
 * [VideoPlayerActivity] then reads it back out of the same cache, so a downloaded
 * video plays with the network out of the loop entirely: no rebuffering, no CDN
 * throttling halfway through.
 *
 * Media3's [DownloadManager] does the work rather than a plain file download,
 * because the streams we sniff are frequently **HLS** (`.m3u8`) — a playlist plus
 * hundreds of segments, which "save the file" cannot express. The download store
 * and the playback cache are one [SimpleCache], so a finished download is a cache
 * hit for the exact URIs playback later asks for.
 *
 * Per-download headers: these CDNs check Referer / Cookie, and for HLS a data
 * source only ever sees *segment* URIs, never the playlist we started from. So
 * each download gets its own downloader ([OwnHeaderDownloaderFactory]) whose
 * requests are rewritten through a [ResolvingDataSource] that re-attaches the
 * page the download was queued from, with the Cookie read live from
 * [CookieManager] so a refreshed session is picked up instead of going stale
 * mid-download.
 *
 * Failures: Media3 hands the exception that ended a download to listeners once
 * and keeps nothing, so [failureListener] classifies it on the spot and
 * [DownloadFailures] stores the verdict for the list to show.
 */
@UnstableApi
object DownloadCenter {

    private const val TAG = "Download"
    private const val PREFS_NAME = "video_downloads"
    private const val KEY_HEADERS = "headers"
    private const val KEY_TITLES = "titles"
    private const val MAX_TITLE_LENGTH = 120
    private const val CACHE_DIR = "video-downloads"
    private const val MAX_PARALLEL = 2
    private const val MAX_PENDING = 16
    private const val DOWNLOAD_THREADS = 3
    private const val TOAST_TITLE_LENGTH = 30
    private const val LOG_MESSAGE_LENGTH = 200

    // Media3 gives up after this many attempts in a row that fetch no new byte.
    // Its default of 5 is about ten seconds of patience (the waits are 0-4s),
    // which a weak-signal moment or a network hand-over outlasts; a download
    // that takes an hour should not die of that. 30 is a little over two minutes
    // of instantly failing requests, longer when each one has to time out.
    private const val MIN_RETRY_COUNT = 30

    /** [DownloadRequest.data] payload, so the list can show something human. */
    private const val META_TITLE = "title"
    private const val META_PAGE = "page"

    /** [Download.stopReason] we set when the user pauses (0 means "not stopped"). */
    const val STOP_REASON_USER = 1

    private var cacheRef: SimpleCache? = null
    private var managerRef: DownloadManager? = null
    private var databaseRef: DatabaseProvider? = null

    // host -> {Referer, User-Agent}. SharedPreferences rather than Room for the
    // same reason as TabPersistence / WatchProgressStore: a Room version bump
    // runs a destructive migration that would wipe bookmarks and history.
    private val headerCache = HashMap<String, Map<String, String>>()
    private var headersLoaded = false

    // download id -> the name the user gave it. Kept beside the index, not in it:
    // a DownloadRequest's data can only be replaced by adding the download again,
    // and DownloadManager answers that by re-queueing a finished download.
    private val titleCache = HashMap<String, String>()
    private var titlesLoaded = false

    // Requests handed to the service but not yet visible in its index. Adding a
    // download is an intent round-trip, so "download and watch now" would launch
    // the player a beat before the index knows the request exists - and an HLS
    // stream started without the download's stream keys picks its own rendition,
    // which is exactly the cache miss this whole path exists to avoid.
    private val pendingRequests = HashMap<String, DownloadRequest>()

    // ---- singletons -------------------------------------------------------

    @Synchronized
    private fun database(context: Context): DatabaseProvider = databaseRef ?: run {
        val created = StandaloneDatabaseProvider(context.applicationContext)
        databaseRef = created
        created
    }

    @Synchronized
    fun cache(context: Context): Cache = cacheRef ?: run {
        val ctx = context.applicationContext
        val dir = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, CACHE_DIR)
        // NoOpCacheEvictor is mandatory here: an evicting cache would silently
        // delete finished downloads to make room, which is the one thing a
        // download must never do.
        val created = SimpleCache(dir, NoOpCacheEvictor(), database(ctx))
        cacheRef = created
        created
    }

    @Synchronized
    fun manager(context: Context): DownloadManager = managerRef ?: run {
        val ctx = context.applicationContext
        // Same index and cache wiring as DownloadManager's five-argument
        // constructor; spelled out so the downloader factory can be ours.
        val created = DownloadManager(
            ctx,
            DefaultDownloadIndex(database(ctx)),
            OwnHeaderDownloaderFactory(ctx, cache(ctx), Executors.newFixedThreadPool(DOWNLOAD_THREADS))
        )
        created.maxParallelDownloads = MAX_PARALLEL
        created.minRetryCount = MIN_RETRY_COUNT
        created.addListener(failureListener(ctx))
        managerRef = created
        created
    }

    /**
     * A downloader per request, each sending the headers of the page *that*
     * download came from.
     *
     * One shared factory could only look headers up by request host, and a
     * playlist routinely names segments on hosts nobody queued anything from; for
     * those the lookup fell back to whichever host entry happened to come last
     * out of a hash map. Queueing a download from another site could therefore
     * change the Referer of one already running.
     */
    private class OwnHeaderDownloaderFactory(
        private val context: Context,
        private val cache: Cache,
        private val executor: Executor
    ) : DownloaderFactory {
        override fun createDownloader(request: DownloadRequest): Downloader {
            val own = ownHeaders(context, request.uri.toString(), pageOf(request))
            val cacheFactory = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(downloadDataSourceFactory(context, own))
            return DefaultDownloaderFactory(cacheFactory, executor).createDownloader(request)
        }
    }

    // ---- failures ---------------------------------------------------------

    /**
     * Records why a download failed, at the only moment that is knowable.
     * Runs on the main looper, like every [DownloadManager.Listener] callback.
     */
    private fun failureListener(context: Context) = object : DownloadManager.Listener {
        override fun onDownloadChanged(
            downloadManager: DownloadManager,
            download: Download,
            finalException: Exception?
        ) {
            val id = download.request.id
            if (download.state != Download.STATE_FAILED) {
                // Retried, resumed or finished: the old verdict no longer describes it.
                DownloadFailures.forget(context, id)
                return
            }
            // Media3 1.4.1 reports a failure exactly once, with its exception. This
            // only guards the verdict we hold against a version that reports a
            // failed download again without one.
            if (finalException == null && DownloadFailures.get(context, id) != null) return
            val failure = describeFailure(download, finalException)
            DownloadFailures.note(context, id, failure)
            DebugLog.e(
                TAG,
                "다운로드 실패 ${failure.tag} host=${failure.host ?: "-"} — " +
                    "${finalException?.javaClass?.simpleName}: " +
                    finalException?.message.orEmpty().take(LOG_MESSAGE_LENGTH)
            )
            val title = runCatching { toEntry(download, titleOverrides(context), emptyMap()).title }
                .getOrDefault("")
            runCatching {
                Toast.makeText(
                    context,
                    "다운로드 실패 ${failure.tag} — ${title.take(TOAST_TITLE_LENGTH)}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
            DownloadFailures.forget(context, download.request.id)
        }
    }

    private fun describeFailure(download: Download, error: Exception?): DownloadFailure {
        val (code, host) = DownloadFailures.classify(error)
        val percent = download.percentDownloaded.takeIf { it.isFinite() }?.toInt() ?: -1
        // startTimeMs restarts on a retry, so this reads "since it was last set going".
        val minutes = ((download.updateTimeMs - download.startTimeMs) / 60_000L)
            .coerceIn(0L, 99_999L).toInt()
        return DownloadFailure(code, host, percent, minutes, System.currentTimeMillis())
    }

    // ---- data sources -----------------------------------------------------

    /**
     * Network factory for one download: [own] headers plus the live cookie are
     * attached to every request it makes, whatever host the request goes to.
     */
    private fun downloadDataSourceFactory(
        context: Context,
        own: Map<String, String>
    ): DataSource.Factory {
        val ctx = context.applicationContext
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        val resolver = ResolvingDataSource.Resolver { dataSpec ->
            val extra = requestHeaders(ctx, own, dataSpec.uri)
            if (extra.isEmpty()) dataSpec else dataSpec.withAdditionalHeaders(extra)
        }
        return ResolvingDataSource.Factory(http, resolver)
    }

    /**
     * Read-only view of the download cache, for playback. Write-back is off on
     * purpose: this cache has no evictor, so letting ordinary streaming fill it
     * would grow it without bound and blur the line between "downloaded" and
     * "happened to be cached".
     */
    fun playbackDataSourceFactory(
        context: Context,
        upstream: DataSource.Factory
    ): DataSource.Factory = CacheDataSource.Factory()
        .setCache(cache(context))
        .setUpstreamDataSourceFactory(upstream)
        .setCacheWriteDataSinkFactory(null)
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    // ---- headers ----------------------------------------------------------

    @Synchronized
    private fun rememberHeaders(context: Context, url: String, referer: String?, ua: String?) {
        val host = hostOf(url) ?: return
        loadHeaders(context)
        val entry = HashMap<String, String>()
        referer?.takeIf { it.isNotBlank() }?.let { entry["Referer"] = it }
        ua?.takeIf { it.isNotBlank() }?.let { entry["User-Agent"] = it }
        if (entry.isEmpty()) return
        headerCache[host] = entry
        persistHeaders(context)
    }

    /**
     * Referer / UA of the page the download of [url] was queued from. The page
     * comes with the request itself ([pageUrl]); the host entry only fills in the
     * User-Agent, and the Referer of a request too old to carry its page.
     */
    @Synchronized
    private fun ownHeaders(context: Context, url: String, pageUrl: String?): Map<String, String> {
        loadHeaders(context)
        val known = headerCache[hostOf(url)]
        val referer = pageUrl?.takeIf { it.isNotBlank() } ?: known?.get("Referer")
        // Every entry carries the app's one User-Agent, so any of them will do.
        val ua = known?.get("User-Agent")
            ?: headerCache.values.firstNotNullOfOrNull { it["User-Agent"] }
        val out = HashMap<String, String>()
        if (!referer.isNullOrBlank()) out["Referer"] = referer
        if (!ua.isNullOrBlank()) out["User-Agent"] = ua
        return out
    }

    /** The page a request was queued from, out of its [DownloadRequest.data]. */
    private fun pageOf(request: DownloadRequest): String? = runCatching {
        JSONObject(String(request.data)).optString(META_PAGE)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /**
     * Headers for one request of a download: its [own] page headers (or, when it
     * has none, whatever is known for the request host) plus the live cookie for
     * this exact URL. Never throws: a header lookup must not kill a download.
     */
    private fun requestHeaders(
        context: Context,
        own: Map<String, String>,
        uri: Uri
    ): Map<String, String> {
        val base = own.ifEmpty { hostHeaders(context, uri) }
        val cookie = runCatching {
            CookieManager.getInstance().getCookie(uri.toString())
        }.getOrNull()
        return if (cookie.isNullOrBlank()) base else base + ("Cookie" to cookie)
    }

    @Synchronized
    private fun hostHeaders(context: Context, uri: Uri): Map<String, String> {
        loadHeaders(context)
        return headerCache[uri.host] ?: emptyMap()
    }

    private fun loadHeaders(context: Context) {
        if (headersLoaded) return
        headersLoaded = true
        val raw = runCatching { prefs(context).getString(KEY_HEADERS, null) }.getOrNull() ?: return
        runCatching {
            val root = JSONObject(raw)
            val hosts = root.keys()
            while (hosts.hasNext()) {
                val host = hosts.next()
                val obj = root.optJSONObject(host) ?: continue
                val entry = HashMap<String, String>()
                val names = obj.keys()
                while (names.hasNext()) {
                    val name = names.next()
                    entry[name] = obj.optString(name)
                }
                if (entry.isNotEmpty()) headerCache[host] = entry
            }
        }.onFailure { DebugLog.e(TAG, "헤더 로드 실패: ${it.message}") }
    }

    private fun persistHeaders(context: Context) {
        runCatching {
            val root = JSONObject()
            headerCache.forEach { (host, entry) ->
                val obj = JSONObject()
                entry.forEach { (name, value) -> obj.put(name, value) }
                root.put(host, obj)
            }
            prefs(context).edit().putString(KEY_HEADERS, root.toString()).apply()
        }.onFailure { DebugLog.e(TAG, "헤더 저장 실패: ${it.message}") }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---- user-given names ---------------------------------------------------

    /**
     * Give the download [id] a name of the user's choosing; a blank [newTitle]
     * goes back to the title it was queued with. Returns the name now in effect,
     * or null when it is the original one again (or the download is gone).
     *
     * The name is what the list shows and what the player, the Cast receiver and
     * the relay notification are handed - nothing on disk is keyed by it.
     */
    @Synchronized
    fun rename(context: Context, id: String, newTitle: String): String? {
        val state = runCatching {
            manager(context).downloadIndex.getDownload(id)?.state
        }.getOrNull()
        // One on its way out counts as gone: ids are URLs, so a name stored now
        // would outlive it and turn up on a later download of the same video.
        if (state == null || state == Download.STATE_REMOVING) return null
        loadTitles(context)
        val title = sanitizeTitle(newTitle)
        if (title.isEmpty()) titleCache.remove(id) else titleCache[id] = title
        persistTitles(context)
        return title.ifEmpty { null }
    }

    /** One line, no control characters, bounded - this is typed-in text. */
    fun sanitizeTitle(raw: String): String =
        raw.map { if (it.isISOControl()) ' ' else it }
            .joinToString("")
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(MAX_TITLE_LENGTH)
            // The cut can land inside an emoji; half a surrogate pair is not text.
            .let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }
            .trim()

    @Synchronized
    private fun titleOverrides(context: Context): Map<String, String> {
        loadTitles(context)
        return HashMap(titleCache)
    }

    @Synchronized
    private fun forgetTitle(context: Context, id: String) {
        loadTitles(context)
        if (titleCache.remove(id) != null) persistTitles(context)
    }

    private fun loadTitles(context: Context) {
        if (titlesLoaded) return
        titlesLoaded = true
        val raw = runCatching { prefs(context).getString(KEY_TITLES, null) }.getOrNull() ?: return
        runCatching {
            val root = JSONObject(raw)
            val ids = root.keys()
            while (ids.hasNext()) {
                val id = ids.next()
                val title = sanitizeTitle(root.optString(id))
                if (title.isNotEmpty()) titleCache[id] = title
            }
        }.onFailure { DebugLog.e(TAG, "이름 로드 실패: ${it.message}") }
    }

    private fun persistTitles(context: Context) {
        runCatching {
            val root = JSONObject()
            titleCache.forEach { (id, title) -> root.put(id, title) }
            prefs(context).edit().putString(KEY_TITLES, root.toString()).apply()
        }.onFailure { DebugLog.e(TAG, "이름 저장 실패: ${it.message}") }
    }

    // ---- enqueue ----------------------------------------------------------

    /**
     * Queue [url] for offline download. HLS goes through [DownloadHelper] so one
     * device-appropriate rendition is picked instead of every bitrate in the
     * master playlist; a progressive file is enqueued directly, since there is
     * nothing to select and preparing it would re-read the container for nothing.
     *
     * [onResult] reports the user-facing outcome on the caller's looper.
     */
    fun enqueue(
        context: Context,
        url: String,
        mime: String?,
        title: String?,
        pageUrl: String?,
        userAgent: String?,
        onResult: (ok: Boolean, message: String) -> Unit
    ) {
        val ctx = context.applicationContext
        rememberHeaders(ctx, url, pageUrl, userAgent)
        val own = ownHeaders(ctx, url, pageUrl)

        val existing = runCatching { manager(ctx).downloadIndex.getDownload(url) }.getOrNull()
        if (existing != null && existing.state != Download.STATE_FAILED) {
            onResult(false, "이미 다운로드 목록에 있어요")
            return
        }

        val data = JSONObject().apply {
            put(META_TITLE, title.orEmpty())
            put(META_PAGE, pageUrl.orEmpty())
        }.toString().toByteArray()

        val resolvedMime = mimeTypeFor(mime, url)
        if (resolvedMime == MimeTypes.APPLICATION_M3U8) {
            val item = MediaItem.Builder()
                .setUri(url)
                .setMimeType(resolvedMime)
                .build()
            enqueueViaHelper(ctx, item, url, data, own, onResult)
        } else {
            val builder = DownloadRequest.Builder(url, Uri.parse(url)).setData(data)
            if (resolvedMime != null) builder.setMimeType(resolvedMime)
            send(ctx, builder.build(), onResult)
        }
    }

    private fun enqueueViaHelper(
        context: Context,
        item: MediaItem,
        url: String,
        data: ByteArray,
        own: Map<String, String>,
        onResult: (Boolean, String) -> Unit
    ) {
        val helper = runCatching {
            DownloadHelper.forMediaItem(
                context,
                item,
                DefaultRenderersFactory(context),
                // The same headers the download itself will send.
                downloadDataSourceFactory(context, own)
            )
        }.getOrElse {
            DebugLog.e(TAG, "HLS 준비 실패: ${it.message}")
            onResult(false, "다운로드를 시작하지 못했어요")
            return
        }
        helper.prepare(object : DownloadHelper.Callback {
            override fun onPrepared(h: DownloadHelper) {
                val request = runCatching { h.getDownloadRequest(url, data) }.getOrNull()
                h.release()
                if (request == null) {
                    onResult(false, "다운로드할 화질을 고르지 못했어요")
                } else {
                    send(context, request, onResult)
                }
            }

            override fun onPrepareError(h: DownloadHelper, e: IOException) {
                h.release()
                DebugLog.e(TAG, "HLS 재생목록 읽기 실패: ${e.message}")
                // A playlist we cannot read offline is usually token-protected.
                // Say so rather than failing silently.
                onResult(false, "재생목록을 읽지 못했어요 (보호된 스트림일 수 있어요)")
            }
        })
    }

    private fun send(
        context: Context,
        request: DownloadRequest,
        onResult: (Boolean, String) -> Unit
    ) {
        runCatching {
            DownloadService.sendAddDownload(
                context, VideoDownloadService::class.java, request, /* foreground = */ true
            )
        }.onSuccess {
            rememberPending(request)
            DebugLog.d(TAG, "다운로드 시작: ${request.uri}")
            onResult(true, "다운로드를 시작했어요")
        }.onFailure {
            DebugLog.e(TAG, "다운로드 시작 실패: ${it.message}")
            onResult(false, "다운로드를 시작하지 못했어요")
        }
    }

    // ---- queries / controls -----------------------------------------------

    /** Every known download, newest first. An unreadable index yields an empty list, never a crash. */
    fun downloads(context: Context): List<DownloadEntry> = runCatching {
        val out = ArrayList<DownloadEntry>()
        val names = titleOverrides(context)
        val failures = DownloadFailures.all(context)
        manager(context).downloadIndex.getDownloads().use { cursor ->
            while (cursor.moveToNext()) out.add(toEntry(cursor.download, names, failures))
        }
        out.sortedByDescending { it.updatedAt }
    }.getOrElse {
        DebugLog.e(TAG, "다운로드 목록 조회 실패: ${it.message}")
        emptyList()
    }

    /** True when this URL is fully downloaded — playback can run with the radio off. */
    fun isDownloaded(context: Context, url: String): Boolean = runCatching {
        manager(context).downloadIndex.getDownload(url)?.state == Download.STATE_COMPLETED
    }.getOrDefault(false)

    /**
     * One-line description of the download behind [url], for the debug log.
     *
     * The byte counts are the whole point. A download that reports 완료 while
     * holding a few KB never fetched its segments - an HLS download whose stream
     * keys came out empty looks exactly like that - and that separates a
     * download-side failure from a playback-side one without having to guess.
     */
    fun describe(context: Context, url: String): String {
        val d = runCatching {
            manager(context).downloadIndex.getDownload(url)
        }.getOrNull() ?: return "다운로드 없음"
        val state = when (d.state) {
            Download.STATE_COMPLETED -> "완료"
            Download.STATE_DOWNLOADING -> "받는 중"
            Download.STATE_QUEUED -> "대기"
            Download.STATE_STOPPED -> "멈춤"
            Download.STATE_FAILED ->
                "실패 ${DownloadFailures.get(context, d.request.id)?.tag ?: "[dl:기록 없음]"}"
            Download.STATE_REMOVING -> "삭제 중"
            Download.STATE_RESTARTING -> "재시작"
            else -> "상태 ${d.state}"
        }
        return "$state, 받음 ${d.bytesDownloaded}B / 전체 ${d.contentLength}B, " +
            "스트림키 ${d.request.streamKeys.size}개, mime=${d.request.mimeType ?: "-"}"
    }

    /**
     * The [MediaItem] to play [url] with, when a download exists for it.
     *
     * This matters most while a download is still running. The request carries the
     * stream keys [DownloadHelper] chose, so an HLS stream plays back the exact
     * rendition being downloaded; without them adaptive selection wanders onto a
     * different bitrate whose segments were never cached, and every byte already
     * on disk is ignored while the same video is pulled twice over the network.
     * Null when nothing was ever queued for this URL — the caller then builds its
     * own item as before.
     */
    fun mediaItemFor(context: Context, url: String): MediaItem? {
        val indexed = runCatching {
            manager(context).downloadIndex.getDownload(url)?.request
        }.getOrNull()
        if (indexed != null) {
            takePending(url)
            return runCatching { indexed.toMediaItem() }.getOrNull()
        }
        return runCatching { peekPending(url)?.toMediaItem() }.getOrNull()
    }

    /**
     * Stream keys of the download (or still-pending request) for [url], empty when
     * there is none. A pure read: unlike [mediaItemFor] it consumes nothing.
     */
    fun streamKeysFor(context: Context, url: String): List<StreamKey> {
        val request = runCatching {
            manager(context).downloadIndex.getDownload(url)?.request
        }.getOrNull() ?: peekPending(url)
        return request?.streamKeys ?: emptyList()
    }

    @Synchronized
    private fun rememberPending(request: DownloadRequest) {
        // Bounded so a long session cannot accumulate requests the index never
        // caught up with; entries are superseded the moment the index has them.
        if (pendingRequests.size >= MAX_PENDING) pendingRequests.clear()
        pendingRequests[request.id] = request
    }

    @Synchronized
    private fun peekPending(url: String): DownloadRequest? = pendingRequests[url]

    @Synchronized
    private fun takePending(url: String) {
        pendingRequests.remove(url)
    }

    /**
     * Referer / User-Agent remembered when this URL was queued. The downloads list
     * plays entries long after the originating tab is gone, and these CDNs still
     * check both for whatever part isn't on disk yet. Cookie is deliberately not
     * included — the player reads that live, so a refreshed session still works.
     */
    @Synchronized
    fun rememberedHeaders(context: Context, url: String): Map<String, String> {
        loadHeaders(context)
        return headerCache[hostOf(url)] ?: headerCache.values.lastOrNull() ?: emptyMap()
    }

    fun remove(context: Context, id: String) {
        runCatching {
            DownloadService.sendRemoveDownload(
                context, VideoDownloadService::class.java, id, /* foreground = */ true
            )
        }.onSuccess {
            // Only once the removal is on its way - a refused one keeps its name.
            forgetTitle(context, id)
            DownloadFailures.forget(context, id)
        }.onFailure { DebugLog.e(TAG, "다운로드 삭제 실패: ${it.message}") }
    }

    fun setPaused(context: Context, id: String, paused: Boolean) {
        runCatching {
            DownloadService.sendSetStopReason(
                context,
                VideoDownloadService::class.java,
                id,
                if (paused) STOP_REASON_USER else Download.STOP_REASON_NONE,
                /* foreground = */ true
            )
        }.onFailure { DebugLog.e(TAG, "일시정지 전환 실패: ${it.message}") }
    }

    /**
     * Restart whatever a process death left half-downloaded.
     *
     * The bytes and the queue survive on their own - partial data stays in the
     * cache and the queue in Media3's index, so nothing is ever fetched from zero
     * again. What does not survive is the *running*: [VideoDownloadService]
     * returns a null scheduler on purpose, so without this the queue simply sits
     * there until the user happens to open the downloads list.
     *
     * Paused downloads are left alone - a user pause is a per-download stop
     * reason, which resuming the service does not clear.
     */
    fun resumeInterrupted(context: Context) {
        val ctx = context.applicationContext
        // Off the main thread: the first call opens the download database and
        // the cache index, and this runs every time the app comes back up.
        Thread {
            val unfinished = runCatching {
                var n = 0
                manager(ctx).downloadIndex.getDownloads(
                    Download.STATE_QUEUED,
                    Download.STATE_DOWNLOADING,
                    Download.STATE_RESTARTING
                ).use { cursor -> while (cursor.moveToNext()) n++ }
                n
            }.getOrDefault(0)
            if (unfinished > 0) {
                // Best-effort: Android 12+ refuses a foreground service started
                // from the background, and the app can be gone again by the time
                // this thread runs. A refused restart just means the downloads
                // list restarts it, exactly as it did before.
                runCatching {
                    DownloadService.sendResumeDownloads(
                        ctx, VideoDownloadService::class.java, /* foreground = */ true
                    )
                }.onSuccess {
                    DebugLog.d(TAG, "중단된 다운로드 ${unfinished}개 이어받기")
                }.onFailure {
                    DebugLog.e(TAG, "다운로드 이어받기 실패: ${it.message}")
                }
            }
        }.start()
    }

    /** Retry a failed download by re-sending its original request. */
    fun retry(context: Context, id: String) {
        val request = runCatching {
            manager(context).downloadIndex.getDownload(id)?.request
        }.getOrNull() ?: return
        send(context, request) { _, _ -> }
    }

    /** Bytes this cache currently occupies on disk. */
    fun usedBytes(context: Context): Long =
        runCatching { cache(context).cacheSpace }.getOrDefault(0L)

    fun mimeTypeFor(mime: String?, url: String): String? {
        val m = mime?.lowercase().orEmpty()
        val u = url.lowercase().substringBefore('?').substringBefore('#')
        return when {
            m.contains("mpegurl") || u.endsWith(".m3u8") -> MimeTypes.APPLICATION_M3U8
            m.contains("mp4") || u.endsWith(".mp4") -> MimeTypes.VIDEO_MP4
            m.contains("webm") || u.endsWith(".webm") -> MimeTypes.VIDEO_WEBM
            else -> null
        }
    }

    private fun hostOf(url: String): String? =
        runCatching { Uri.parse(url).host }.getOrNull()?.takeIf { it.isNotBlank() }

    /** Flatten Media3's [Download] so no unstable type leaks into the UI layer. */
    private fun toEntry(
        d: Download,
        names: Map<String, String>,
        failures: Map<String, DownloadFailure>
    ): DownloadEntry {
        val meta = runCatching { JSONObject(String(d.request.data)) }.getOrNull()
        val url = d.request.uri.toString()
        val originalTitle = meta?.optString(META_TITLE).orEmpty().ifBlank { fallbackTitle(url) }
        val status = when (d.state) {
            Download.STATE_COMPLETED -> DownloadStatus.COMPLETED
            Download.STATE_FAILED -> DownloadStatus.FAILED
            Download.STATE_STOPPED -> DownloadStatus.PAUSED
            Download.STATE_DOWNLOADING -> DownloadStatus.DOWNLOADING
            Download.STATE_REMOVING -> DownloadStatus.REMOVING
            else -> DownloadStatus.QUEUED
        }
        return DownloadEntry(
            id = d.request.id,
            url = url,
            title = names[d.request.id] ?: originalTitle,
            originalTitle = originalTitle,
            pageUrl = meta?.optString(META_PAGE).orEmpty(),
            status = status,
            // percentDownloaded is NaN until the total length is known.
            percent = if (d.percentDownloaded.isFinite()) d.percentDownloaded else 0f,
            bytesDownloaded = d.bytesDownloaded,
            contentLength = d.contentLength,
            updatedAt = d.updateTimeMs,
            mime = d.request.mimeType,
            // Only while it is failed: a verdict left behind by a missed removal
            // must not show up on a later download of the same address.
            failure = if (status == DownloadStatus.FAILED) failures[d.request.id] else null
        )
    }

    private fun fallbackTitle(url: String): String =
        runCatching { Uri.parse(url).lastPathSegment }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: url.substringBefore('?').substringAfterLast('/').ifBlank { "영상" }
}
