// Local check for player/DownloadFailure.kt - see run.sh in this directory.
// Builds the exceptions a failed Media3 download really ends with and checks the
// code, the reported host and the text each one is given.
package com.playerbrowser.app.player

import android.net.Uri
import androidx.media3.common.ParserException
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

private var checks = 0
private var failed = 0

private fun check(name: String, actual: Any?, expected: Any?) {
    checks++
    if (actual != expected) {
        failed++
        println("FAIL $name: expected <$expected> but was <$actual>")
    }
}

fun main() {
    val spec = DataSpec.Builder().setUri(Uri.parse("https://cdn7.example.com/v/seg-12.ts?token=SECRET")).build()
    val open = HttpDataSource.HttpDataSourceException.TYPE_OPEN
    val read = HttpDataSource.HttpDataSourceException.TYPE_READ
    val netFail = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
    val netTimeout = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT

    fun http(cause: IOException, type: Int, reason: Int = netFail) =
        HttpDataSource.HttpDataSourceException(cause, spec, reason, type)

    val forbidden = HttpDataSource.InvalidResponseCodeException(
        403, "Forbidden", null, emptyMap(), spec, ByteArray(0)
    )
    check("403 code", DownloadFailures.classify(forbidden).first, "http:403")
    check("403 host", DownloadFailures.classify(forbidden).second, "cdn7.example.com")
    val gone = HttpDataSource.InvalidResponseCodeException(410, "Gone", null, emptyMap(), spec, ByteArray(0))
    check("410 wrapped", DownloadFailures.classify(IOException("outer", gone)).first, "http:410")
    check("410 wrapped host", DownloadFailures.classify(IOException("outer", gone)).second, "cdn7.example.com")

    check("timeout open", DownloadFailures.classify(http(SocketTimeoutException("t"), open, netTimeout)).first, "timeout:open")
    check("timeout read", DownloadFailures.classify(http(SocketTimeoutException("t"), read, netTimeout)).first, "timeout:read")
    check("dns", DownloadFailures.classify(http(UnknownHostException("Unable to resolve host"), open)).first, "dns")
    check("connect", DownloadFailures.classify(http(ConnectException("Failed to connect"), open)).first, "connect")
    check("socket read", DownloadFailures.classify(http(SocketException("Connection reset"), read)).first, "socket:read")
    check(
        "socket nested",
        DownloadFailures.classify(http(IOException("wrap", SocketException("abort")), read)).first,
        "socket:read"
    )
    check("tls open", DownloadFailures.classify(http(SSLHandshakeException("handshake"), open)).first, "tls:open")
    check("eof read", DownloadFailures.classify(http(EOFException(), read)).first, "eof:read")
    check(
        "bare http",
        DownloadFailures.classify(
            HttpDataSource.HttpDataSourceException("boom", spec, PlaybackException.ERROR_CODE_IO_UNSPECIFIED, read)
        ).first,
        "net:${PlaybackException.ERROR_CODE_IO_UNSPECIFIED}:read"
    )

    val full = CacheDataSink.CacheDataSinkException(IOException("write failed: ENOSPC (No space left on device)"))
    check("disk full", DownloadFailures.classify(full).first, "disk:full")
    check("disk full host", DownloadFailures.classify(full).second, null)
    check("disk", DownloadFailures.classify(Cache.CacheException("index broken")).first, "disk")
    check("parse", DownloadFailures.classify(ParserException.createForMalformedManifest("bad", null)).first, "parse")
    check(
        "range",
        DownloadFailures.classify(
            DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        ).first,
        "range"
    )
    check(
        "http file-not-found is not disk",
        DownloadFailures.classify(
            http(java.io.FileNotFoundException("https://cdn7.example.com/v/a.mp4?token=SECRET"), open)
        ).first,
        "net:$netFail:open"
    )
    check("local file-not-found is disk", DownloadFailures.classify(java.io.FileNotFoundException("/x/y")).first, "disk")
    check("null", DownloadFailures.classify(null), "unknown" to null)
    check("plain io", DownloadFailures.classify(IOException("weird")).first, "io:IOException")
    check("other", DownloadFailures.classify(IllegalStateException("x")).first, "err:IllegalStateException")
    // A long chain is cut, not followed for ever.
    var deep: Throwable = IOException("leaf")
    repeat(50) { deep = IOException("layer $it", deep) }
    check("deep chain", DownloadFailures.classify(deep).first, "io:IOException")

    check("tag full", DownloadFailure("http:403", "h", 62, 47, 0L).tag, "[dl:http:403 62% 47m]")
    check("tag no percent", DownloadFailure("dns", null, -1, 3, 0L).tag, "[dl:dns 3m]")
    check("tag bare", DownloadFailure("unknown", null, -1, -1, 0L).tag, "[dl:unknown]")
    val expired = DownloadFailure("http:403", null, 1, 1, 0L).hint
    check("hint 403 mentions expiry", expired.contains("만료"), true)
    check("hint 404", DownloadFailure("http:404", null, 1, 1, 0L).hint.contains("파일이 없"), true)
    check("hint 503", DownloadFailure("http:503", null, 1, 1, 0L).hint.contains("잠시 뒤"), true)
    check("hint 429", DownloadFailure("http:429", null, 1, 1, 0L).hint.contains("잠시 뒤"), true)
    check("hint timeout", DownloadFailure("timeout:read", null, 1, 1, 0L).hint.contains("연결이 끊겼"), true)
    check("hint disk", DownloadFailure("disk:full", null, 1, 1, 0L).hint.contains("저장 공간"), true)
    check("hint io is neutral", DownloadFailure("io:IOException", null, 1, 1, 0L).hint.contains("연결"), false)
    check("hint range is not a dropped connection", DownloadFailure("range", null, 1, 1, 0L).hint.contains("끊겼"), false)
    check("hint cleartext is not a dropped connection", DownloadFailure("cleartext", null, 1, 1, 0L).hint.contains("끊겼"), false)
    check("hint socket", DownloadFailure("socket:read", null, 1, 1, 0L).hint.contains("연결이 끊겼"), true)
    // No code may leak the query string of the failing request.
    val all = listOf(forbidden, gone, full, http(SocketException("x"), read))
    check("no token in any code", all.none { DownloadFailures.classify(it).toString().contains("SECRET") }, true)

    println("$checks checks, $failed failed")
    if (failed > 0) kotlin.system.exitProcess(1)
}
