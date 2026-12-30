package com.playerbrowser.app.player

import android.content.Context
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.Cache
import com.playerbrowser.app.network.DebugLog
import org.json.JSONObject
import java.io.EOFException
import java.io.FileNotFoundException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Why a download gave up, recorded at the moment it failed.
 *
 * Media3 keeps only "failed": the exception that ended a download is handed to
 * listeners once and then dropped, and [androidx.media3.exoplayer.offline.Download.failureReason]
 * is never anything but "unknown". Without this record the list could say nothing
 * better than "실패", and the user had no code to read back to us.
 */
data class DownloadFailure(
    /** `http:403`, `timeout:read`, `disk:full`, ... - see [DownloadFailures.classify]. */
    val code: String,
    /** Host of the request that failed. Never the full URL: its query holds tokens. */
    val host: String?,
    /** How far the download had got, or -1 when unknown. */
    val percent: Int,
    /** Minutes since it was queued (or last retried), or -1 when unknown. */
    val minutes: Int,
    val at: Long
) {
    /** `[dl:http:403 62% 47m]` - what the list and the toast show. */
    val tag: String
        get() = buildString {
            append("[dl:").append(code)
            if (percent >= 0) append(' ').append(percent).append('%')
            if (minutes >= 0) append(' ').append(minutes).append('m')
            append(']')
        }

    /** One line on what the code means and what to try. */
    val hint: String
        get() {
            val http = code.takeIf { it.startsWith("http:") }?.removePrefix("http:")?.toIntOrNull()
            return when {
                http == 401 || http == 403 || http == 410 ->
                    "서버가 거부했어요(주소가 만료됐을 수 있어요) — ↻ 로 안 되면 페이지를 다시 열어 새로 받으세요"
                http == 404 -> "서버에 파일이 없어요 — 페이지를 다시 열어 새로 받으세요"
                http == 429 || (http != null && http >= 500) ->
                    "서버가 요청을 막거나 오류를 냈어요 — 잠시 뒤 ↻ 하면 받은 데서 이어받아요"
                http != null -> "서버 응답이 이상해요 — ↻ 하면 받은 데서 이어받아요"
                code.startsWith("disk") -> "저장하지 못했어요 — 저장 공간을 확인한 뒤 ↻"
                code == "parse" || code == "ctype" ->
                    "영상이 아닌 응답이 왔어요(주소 만료·차단일 수 있어요)"
                // Not a dropped connection, and a retry is unlikely to change it.
                code == "range" || code == "cleartext" ->
                    "서버 응답이 맞지 않아요 — ↻ 로 안 되면 페이지를 다시 열어 새로 받으세요"
                code == "unknown" || code.startsWith("err") || code.startsWith("io") ->
                    "↻ 하면 받은 데서 이어받아요"
                else -> "연결이 끊겼어요 — ↻ 하면 받은 데서 이어받아요"
            }
        }
}

/** Classifies download failures and keeps the verdicts across process death. */
@UnstableApi
internal object DownloadFailures {

    private const val TAG = "Download"
    private const val PREFS_NAME = "video_download_failures"
    private const val KEY_FAILURES = "failures"
    private const val MAX_KEPT = 40
    private const val MAX_CHAIN = 8
    private const val MAX_CODE_LENGTH = 48
    private const val MAX_NAME_LENGTH = 24

    private val records = HashMap<String, DownloadFailure>()
    private var loaded = false

    // ---- classification ---------------------------------------------------

    /**
     * Code and failing host for the exception that ended a download.
     *
     * The interesting exception is rarely the outermost one - an HTTP data source
     * wraps the socket error that tells a timeout from a reset - so the whole
     * cause chain is searched, most telling type first.
     */
    fun classify(error: Throwable?): Pair<String, String?> {
        if (error == null) return "unknown" to null
        val chain = generateSequence(error) { it.cause }.take(MAX_CHAIN).toList()
        val http = chain.firstNotNullOfOrNull { it as? HttpDataSource.HttpDataSourceException }
        val host = http?.let { runCatching { it.dataSpec.uri.host }.getOrNull() }
            ?.takeIf { it.isNotBlank() }
        // open = never got a response, read = the stream died part-way.
        val phase = when (http?.type) {
            HttpDataSource.HttpDataSourceException.TYPE_OPEN -> ":open"
            HttpDataSource.HttpDataSourceException.TYPE_READ -> ":read"
            else -> ""
        }
        return codeOf(chain, http, phase) to host
    }

    private fun codeOf(
        chain: List<Throwable>,
        http: HttpDataSource.HttpDataSourceException?,
        phase: String
    ): String {
        chain.firstNotNullOfOrNull { it as? HttpDataSource.InvalidResponseCodeException }
            ?.let { return "http:${it.responseCode}" }
        if (chain.any { isOutOfSpace(it) }) return "disk:full"
        // FileNotFoundException is a disk problem only off the network: an HTTP
        // connection throws the same type (its message the address) for a 404.
        val missingFile = http == null && chain.any { it is FileNotFoundException }
        if (missingFile || chain.any { it is Cache.CacheException }) return "disk"
        // Subclasses before their parents: ConnectException is a SocketException.
        if (chain.any { it is SocketTimeoutException }) return "timeout$phase"
        if (chain.any { it is UnknownHostException }) return "dns"
        if (chain.any { it is SSLException }) return "tls$phase"
        if (chain.any { it is ConnectException || it is NoRouteToHostException }) return "connect"
        if (chain.any { it is SocketException }) return "socket$phase"
        if (chain.any { it is EOFException }) return "eof$phase"
        if (chain.any { it is ProtocolException }) return "proto$phase"
        if (chain.any { it is ParserException }) return "parse"
        if (chain.any { it is HttpDataSource.InvalidContentTypeException }) return "ctype"
        if (chain.any { it is HttpDataSource.CleartextNotPermittedException }) return "cleartext"
        val outOfRange = chain.any {
            it is DataSourceException &&
                it.reason == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
        }
        if (outOfRange) return "range"
        if (http != null) return "net:${http.reason}$phase"
        val root = chain.last()
        return (if (root is IOException) "io:" else "err:") + nameOf(root)
    }

    private fun isOutOfSpace(error: Throwable): Boolean {
        val message = error.message ?: return false
        return message.contains("ENOSPC") || message.contains("No space left", ignoreCase = true)
    }

    private fun nameOf(error: Throwable): String =
        error.javaClass.simpleName.filter { it.isLetterOrDigit() }.take(MAX_NAME_LENGTH)
            .ifEmpty { "Unknown" }

    // ---- store ------------------------------------------------------------

    @Synchronized
    fun note(context: Context, id: String, failure: DownloadFailure) {
        load(context)
        records[id] = failure
        if (records.size > MAX_KEPT) {
            // Ids are URLs and a removal can be missed across a process death, so
            // the oldest verdicts go rather than letting the map grow for ever.
            records.entries.sortedBy { it.value.at }
                .take(records.size - MAX_KEPT)
                .forEach { records.remove(it.key) }
        }
        persist(context)
    }

    @Synchronized
    fun forget(context: Context, id: String) {
        load(context)
        if (records.remove(id) != null) persist(context)
    }

    @Synchronized
    fun get(context: Context, id: String): DownloadFailure? {
        load(context)
        return records[id]
    }

    @Synchronized
    fun all(context: Context): Map<String, DownloadFailure> {
        load(context)
        return HashMap(records)
    }

    private fun load(context: Context) {
        if (loaded) return
        loaded = true
        val raw = runCatching { prefs(context).getString(KEY_FAILURES, null) }.getOrNull() ?: return
        runCatching {
            val root = JSONObject(raw)
            val ids = root.keys()
            while (ids.hasNext()) {
                val id = ids.next()
                val obj = root.optJSONObject(id) ?: continue
                val code = obj.optString("c").take(MAX_CODE_LENGTH)
                if (code.isBlank()) continue
                records[id] = DownloadFailure(
                    code = code,
                    host = obj.optString("h").ifBlank { null },
                    percent = obj.optInt("p", -1),
                    minutes = obj.optInt("m", -1),
                    at = obj.optLong("t", 0L)
                )
            }
        }.onFailure { DebugLog.e(TAG, "실패 기록 로드 실패: ${it.message}") }
    }

    private fun persist(context: Context) {
        runCatching {
            val root = JSONObject()
            records.forEach { (id, failure) ->
                root.put(
                    id,
                    JSONObject().apply {
                        put("c", failure.code)
                        put("h", failure.host.orEmpty())
                        put("p", failure.percent)
                        put("m", failure.minutes)
                        put("t", failure.at)
                    }
                )
            }
            prefs(context).edit().putString(KEY_FAILURES, root.toString()).apply()
        }.onFailure { DebugLog.e(TAG, "실패 기록 저장 실패: ${it.message}") }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
