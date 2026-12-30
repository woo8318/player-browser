package com.playerbrowser.app.cast.relay

import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import kotlin.system.exitProcess

// Local harness for the pure-JVM half of the Cast phone relay. Not part of the
// app or the Gradle build - see run.sh next to this file.

private var failures = 0
private var checks = 0

private fun check(name: String, ok: Boolean, detail: () -> String = { "" }) {
    checks++
    if (ok) {
        println("  ok   $name")
    } else {
        failures++
        println("  FAIL $name ${detail()}")
    }
}

private class Blob(val bytes: ByteArray, val type: String?, val finalUrl: String? = null, val unknownLength: Boolean = false)

private class FakeUpstream(private val blobs: Map<String, Blob>) : RelayUpstream {
    val opened = java.util.Collections.synchronizedList(ArrayList<String>())

    override fun open(url: String, position: Long, length: Long): RelayStream {
        opened.add("$url@$position+$length")
        if (url.contains("/forbidden")) throw RelayHttpException(403)
        if (url.contains("/broken")) throw IOException("connect failed")
        val blob = blobs[url] ?: throw RelayHttpException(404)
        if (position > blob.bytes.size) throw RelayHttpException(416)
        val end = if (length < 0) blob.bytes.size.toLong() else minOf(blob.bytes.size.toLong(), position + length)
        var cursor = position.toInt()
        return object : RelayStream {
            override val length: Long = if (blob.unknownLength) -1 else end - position
            override val finalUrl: String = blob.finalUrl ?: url
            override val contentType: String? = blob.type
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (cursor >= end) return -1
                // Deliberately short reads, like a real network source.
                val n = minOf(length, (end - cursor).toInt(), 1000)
                System.arraycopy(blob.bytes, cursor, buffer, offset, n)
                cursor += n
                return n
            }
            override fun close() {}
        }
    }
}

private fun tsBytes(packets: Int, seed: Int, junkPrefix: Int = 0): ByteArray {
    val out = ByteArray(junkPrefix + packets * 188)
    for (i in 0 until junkPrefix) out[i] = (0x89 + i).toByte()
    for (p in 0 until packets) {
        val base = junkPrefix + p * 188
        out[base] = 0x47
        for (i in 1 until 188) out[base + i] = ((seed * 31 + p * 7 + i) and 0x7F or 0x80).toByte().let { if (it == 0x47.toByte()) 0x48 else it }
    }
    return out
}

private fun mp4Bytes(size: Int): ByteArray {
    val out = ByteArray(size) { (it * 13 + 5).toByte() }
    val head = byteArrayOf(0, 0, 0, 0x20, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
    System.arraycopy(head, 0, out, 0, head.size)
    return out
}

private val MASTER = """
#EXTM3U
#EXT-X-VERSION:6
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="ko",DEFAULT=YES,URI="audio/ko/index.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="muxed",DEFAULT=NO
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="en",DEFAULT=NO,URI="audio/en/index.m3u8"
#EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="sub",NAME="ko",URI="subs/ko.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,AUDIO="aud"
360/index.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=900000,RESOLUTION=640x360,AUDIO="aud"
360/index.m3u8

#EXT-X-STREAM-INF:BANDWIDTH=2800000,RESOLUTION=1280x720,AUDIO="aud"
720/index.m3u8?token=a.b.c&x=1
#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=100000,URI="720/iframe.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,AUDIO="aud"
https://other.example/1080/index.m3u8
""".trimIndent().replace("\n", "\r\n")

private val MEDIA_720 = """
#EXTM3U
#EXT-X-VERSION:4
#EXT-X-TARGETDURATION:4
#EXT-X-KEY:METHOD=AES-128,URI="key.bin",IV=0x00000000000000000000000000000001
#EXTINF:4.0,
seg0.ts
#EXTINF:4.0,
#EXT-X-BYTERANGE:1880@0
big.ts
#EXTINF:4.0,
https://edge.example/abs/seg2.jpg?sig=zzz
#EXT-X-KEY:METHOD=NONE
#EXTINF:4.0,
../shared/enc.bin
#EXT-X-SESSION-DATA:DATA-ID="x",URI="data:text/plain,hi"
#EXT-X-ENDLIST
""".trimIndent()

fun main() {
    val base = "https://cdn.example/v"
    val seg0 = tsBytes(40, 1)
    val big = tsBytes(100, 2)
    val seg2 = tsBytes(30, 3, junkPrefix = 16)
    val enc = ByteArray(9400) { (it * 197 + 11).toByte() }.also { it[0] = 0x11 }
    val key = ByteArray(16) { it.toByte() }
    val mp4 = mp4Bytes(300_000)
    val blobs = mapOf(
        "$base/master.m3u8" to Blob(MASTER.toByteArray(), "application/vnd.apple.mpegurl"),
        // Served after a redirect: relative URIs must resolve against the final URL.
        "$base/720/index.m3u8?token=a.b.c&x=1" to Blob(
            MEDIA_720.toByteArray(), "text/plain", finalUrl = "https://redir.example/hls/720/index.m3u8?token=a.b.c&x=1"
        ),
        "https://redir.example/hls/720/seg0.ts" to Blob(seg0, "video/mp2t"),
        "https://redir.example/hls/720/big.ts" to Blob(big, null),
        "https://edge.example/abs/seg2.jpg?sig=zzz" to Blob(seg2, "image/jpeg"),
        "https://redir.example/hls/shared/enc.bin" to Blob(enc, "application/octet-stream"),
        "https://redir.example/hls/720/key.bin" to Blob(key, "application/octet-stream"),
        "$base/file.mp4" to Blob(mp4, "video/mp4"),
        "$base/chunked.mp4" to Blob(mp4, "video/mp4", unknownLength = true),
        "$base/empty.bin" to Blob(ByteArray(0), null)
    )
    val upstream = FakeUpstream(blobs)
    val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    val resolve: (String, String) -> String = { b, r -> URI(b).resolve(r).toString() }
    val server = RelayServer(InetAddress.getLoopbackAddress(), resolve) { logs.add(it) }
    server.start()
    println("server ${server.host}:${server.port} running=${server.isRunning}")

    val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    fun get(url: String, method: String = "GET", vararg headers: Pair<String, String>): HttpResponse<ByteArray> {
        val b = HttpRequest.newBuilder(URI(url)).method(method, HttpRequest.BodyPublishers.noBody())
        headers.forEach { (k, v) -> b.header(k, v) }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
    }
    fun HttpResponse<ByteArray>.h(name: String): String? = headers().firstValue(name).orElse(null)
    fun HttpResponse<ByteArray>.text(): String = String(body(), Charsets.UTF_8)
    val prefix = "http://${server.host}:${server.port}/r/"

    println("\n[1] unit: RelayHttp")
    check("range open", RelayHttp.parseRange("bytes=100-").let { it != null && it.start == 100L && it.end == null })
    check("range closed", RelayHttp.parseRange(" bytes=5-9 ").let { it != null && it.start == 5L && it.end == 9L })
    check("range inverted", RelayHttp.parseRange("bytes=9-5") == null)
    check("range suffix", RelayHttp.parseRange("bytes=-500") == null)
    check("range multi", RelayHttp.parseRange("bytes=0-1,5-9") == null)
    check("range null", RelayHttp.parseRange(null) == null)
    check("sniff ts", RelayHttp.sniffContentType(seg0, minOf(seg0.size, 4096)) == "video/mp2t")
    check("sniff ts junk prefix", RelayHttp.sniffContentType(seg2, minOf(seg2.size, 4096)) == "video/mp2t")
    check("sniff mp4", RelayHttp.sniffContentType(mp4, 4096) == "video/mp4")
    check("sniff random", RelayHttp.sniffContentType(enc, 4096) == null) { "got ${RelayHttp.sniffContentType(enc, 4096)}" }
    check("sniff key", RelayHttp.sniffContentType(key, 16) == null)
    check("sniff vtt", RelayHttp.sniffContentType("WEBVTT\n\n".toByteArray(), 8) == "text/vtt")
    check("sniff empty", RelayHttp.sniffContentType(ByteArray(0), 0) == null)
    check("ext ts", RelayHttp.typeByExtension("https://a/b/c.TS?x=1.mp4") == "video/mp2t")
    check("ext none", RelayHttp.typeByExtension("https://a.b.c/stream/m3u8/eyJ0.aaa.bbb") == null) { "got ${RelayHttp.typeByExtension("https://a.b.c/stream/m3u8/eyJ0.aaa.bbb")}" }
    check("ext host dot only", RelayHttp.typeByExtension("https://cdn.mp4/") == null)
    check("safeName", RelayHttp.safeName("https://a/b/se g%20(1).ts?q=/x.y", "media") == "seg201.ts") { RelayHttp.safeName("https://a/b/se g%20(1).ts?q=/x.y", "media") }
    check("safeName fallback", RelayHttp.safeName("https://a/", "media") == "media")
    check("preflight echo", RelayHttp.preflightHeaders("range, x-custom").any { it.first.equals("Access-Control-Allow-Headers", true) && it.second == "range, x-custom" })
    check("preflight inject", RelayHttp.preflightHeaders("a\r\nSet-Cookie: x=1").none { it.second.contains("Set-Cookie") })

    println("\n[2] unit: HlsRelayRewriter")
    check("looks playlist", HlsRelayRewriter.looksLikePlaylist("\uFEFF \n#EXTM3U\n".toByteArray(), 12))
    check("looks not playlist", !HlsRelayRewriter.looksLikePlaylist(seg0, 100))
    val mapped = { u: String -> "R<$u>" }
    val plain = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", null, resolve, mapped)
    check("no filter keeps 4 stream-inf", Regex("#EXT-X-STREAM-INF").findAll(plain).count() == 4)
    check("no filter keeps iframe", plain.contains("#EXT-X-I-FRAME-STREAM-INF"))
    check("variant resolved", plain.contains("R<$base/720/index.m3u8?token=a.b.c&x=1>")) { plain }
    check("audio uri rewritten", plain.contains("URI=\"R<$base/audio/ko/index.m3u8>\""))
    check("abs variant rewritten", plain.contains("R<https://other.example/1080/index.m3u8>"))
    check("no CR left", !plain.contains('\r'))
    // Unique variant URLs: 360 (0, listed twice), 720 (1), 1080 (2). Audio with URI: ko (0), en (1).
    val f = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", VariantFilter(setOf(1), setOf(1)), resolve, mapped)
    check("filter keeps one stream-inf", Regex("#EXT-X-STREAM-INF").findAll(f).count() == 1) { f }
    check("filter keeps 720", f.contains("R<$base/720/index.m3u8?token=a.b.c&x=1>") && !f.contains("360/") && !f.contains("1080"))
    check("filter keeps en audio only", f.contains("audio/en/") && !f.contains("audio/ko/"))
    check("filter keeps uri-less audio", f.contains("NAME=\"muxed\""))
    check("filter drops iframe", !f.contains("I-FRAME"))
    check("filter keeps subtitles", f.contains("subs/ko.m3u8"))
    val dup = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", VariantFilter(setOf(0), emptySet()), resolve, mapped)
    check("duplicate url shares index", Regex("#EXT-X-STREAM-INF").findAll(dup).count() == 2 && dup.contains("audio/ko/") && dup.contains("audio/en/")) { dup }
    // Media3 counts I-frame variants in the same list: 360 (0), 720 (1), iframe (2), 1080 (3).
    val last = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", VariantFilter(setOf(3), emptySet()), resolve, mapped)
    check("iframe consumes an index: 3 is 1080", Regex("#EXT-X-STREAM-INF").findAll(last).count() == 1 && last.contains("other.example/1080") && !last.contains("I-FRAME")) { last }
    val withIframe = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", VariantFilter(setOf(1, 2), emptySet()), resolve, mapped)
    check("selected iframe variant is kept", withIframe.contains("#EXT-X-I-FRAME-STREAM-INF") && withIframe.contains("URI=\"R<$base/720/iframe.m3u8>\"") && Regex("#EXT-X-STREAM-INF").findAll(withIframe).count() == 1) { withIframe }
    val onlyIframe = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", VariantFilter(setOf(2), emptySet()), resolve, mapped)
    check("only an iframe variant selected voids the filter", Regex("#EXT-X-STREAM-INF").findAll(onlyIframe).count() == 4) { onlyIframe }
    val none = HlsRelayRewriter.rewrite(MASTER, "$base/master.m3u8", VariantFilter(setOf(9), setOf(9)), resolve, mapped)
    check("filter with no match is void", Regex("#EXT-X-STREAM-INF").findAll(none).count() == 4 && none.contains("I-FRAME") && none.contains("audio/ko/")) { none }
    val media = HlsRelayRewriter.rewrite(MEDIA_720, "https://redir.example/hls/720/index.m3u8?token=a.b.c&x=1", VariantFilter(setOf(1), emptySet()), resolve, mapped)
    check("media key rewritten", media.contains("URI=\"R<https://redir.example/hls/720/key.bin>\",IV=0x")) { media }
    check("media seg rewritten", media.contains("\nR<https://redir.example/hls/720/seg0.ts>\n"))
    check("media abs rewritten", media.contains("R<https://edge.example/abs/seg2.jpg?sig=zzz>"))
    check("media dotdot", media.contains("R<https://redir.example/hls/shared/enc.bin>"))
    check("media data uri untouched", media.contains("URI=\"data:text/plain,hi\""))
    check("media tags untouched", media.contains("#EXT-X-BYTERANGE:1880@0") && media.contains("#EXT-X-KEY:METHOD=NONE") && media.contains("#EXT-X-ENDLIST"))

    println("\n[3] http: HLS session")
    val hls = server.openSession("$base/master.m3u8", "application/vnd.apple.mpegurl", upstream, VariantFilter(setOf(1), setOf(0)))
    check("entry url shape", hls.entryRelayUrl.startsWith(prefix + hls.token + "/") && hls.entryRelayUrl.endsWith("/master.m3u8")) { hls.entryRelayUrl }
    val m = get(hls.entryRelayUrl)
    check("master 200", m.statusCode() == 200) { "${m.statusCode()}" }
    check("master type", m.h("Content-Type") == "application/vnd.apple.mpegurl")
    check("master cors", m.h("Access-Control-Allow-Origin") == "*")
    check("master length", m.h("Content-Length")?.toInt() == m.body().size)
    check("master no-store", m.h("Cache-Control") == "no-store")
    val mText = m.text()
    check("master starts with tag", mText.startsWith("#EXTM3U"))
    check("master filtered", Regex("#EXT-X-STREAM-INF").findAll(mText).count() == 1 && !mText.contains("I-FRAME")) { mText }
    val uriLines = mText.lines().filter { it.isNotBlank() && !it.startsWith("#") }
    check("master uris all relayed", uriLines.isNotEmpty() && uriLines.all { it.startsWith(prefix + hls.token + "/") }) { uriLines.toString() }
    check("master attr uris relayed", Regex("URI=\"([^\"]*)\"").findAll(mText).all { it.groupValues[1].startsWith(prefix) })
    val variantUrl = uriLines.first()
    check("variant name kept", variantUrl.endsWith("/index.m3u8")) { variantUrl }
    val v = get(variantUrl, "GET", "Range" to "bytes=0-")
    check("variant 200 despite range", v.statusCode() == 200) { "${v.statusCode()}" }
    val vText = v.text()
    val vUris = vText.lines().filter { it.isNotBlank() && !it.startsWith("#") }
    check("variant has 4 segments", vUris.size == 4) { vText }
    check("variant uris relayed", vUris.all { it.startsWith(prefix + hls.token + "/") })
    val keyUrl = Regex("URI=\"(http[^\"]*)\"").find(vText)?.groupValues?.get(1)
    check("key uri relayed", keyUrl != null && keyUrl.startsWith(prefix))
    check("data uri kept", vText.contains("URI=\"data:text/plain,hi\""))

    val s0 = get(vUris[0])
    check("seg0 200", s0.statusCode() == 200)
    check("seg0 bytes", s0.body().contentEquals(seg0))
    check("seg0 type", s0.h("Content-Type") == "video/mp2t")
    check("seg0 length", s0.h("Content-Length")?.toInt() == seg0.size)
    check("seg0 accept-ranges", s0.h("Accept-Ranges") == "bytes")
    val s0head = get(vUris[0], "HEAD")
    check("seg0 HEAD", s0head.statusCode() == 200 && s0head.body().isEmpty() && s0head.h("Content-Type") == "video/mp2t" && s0head.h("Content-Length")?.toInt() == seg0.size) {
        "${s0head.statusCode()} ${s0head.h("Content-Type")} ${s0head.h("Content-Length")} body=${s0head.body().size}"
    }
    val br = get(vUris[1], "GET", "Range" to "bytes=0-1879")
    check("byterange 206", br.statusCode() == 206) { "${br.statusCode()}" }
    check("byterange body", br.body().contentEquals(big.copyOfRange(0, 1880)))
    check("byterange header", br.h("Content-Range") == "bytes 0-1879/*") { "${br.h("Content-Range")}" }
    val br2 = get(vUris[1], "GET", "Range" to "bytes=1880-3759")
    check("byterange mid body", br2.statusCode() == 206 && br2.body().contentEquals(big.copyOfRange(1880, 3760)))
    check("byterange mid type", br2.h("Content-Type") == "video/mp2t") { "${br2.h("Content-Type")}" }
    val s2 = get(vUris[2])
    check("disguised jpg sniffed as ts", s2.h("Content-Type") == "video/mp2t" && s2.body().contentEquals(seg2)) { "${s2.h("Content-Type")}" }
    val e = get(vUris[3])
    check("encrypted segment falls back to mp2t", e.h("Content-Type") == "video/mp2t" && e.body().contentEquals(enc)) { "${e.h("Content-Type")}" }
    val k = get(keyUrl!!)
    check("key bytes", k.statusCode() == 200 && k.body().contentEquals(key))
    check("key type octet", k.h("Content-Type") == "application/octet-stream") { "${k.h("Content-Type")}" }
    check("upstream saw redirected segment url", upstream.opened.any { it.startsWith("https://redir.example/hls/720/seg0.ts@0+-1") }) { upstream.opened.toString() }

    println("\n[4] http: progressive session")
    val prog = server.openSession("$base/file.mp4", "video/mp4", upstream, null)
    check("mp4 entry name", prog.entryRelayUrl.endsWith("/file.mp4"))
    val full = get(prog.entryRelayUrl)
    check("mp4 full", full.statusCode() == 200 && full.body().contentEquals(mp4) && full.h("Content-Type") == "video/mp4" && full.h("Content-Length")?.toInt() == mp4.size)
    val open = get(prog.entryRelayUrl, "GET", "Range" to "bytes=1000-")
    check("mp4 open range", open.statusCode() == 206 && open.h("Content-Range") == "bytes 1000-299999/300000" && open.body().contentEquals(mp4.copyOfRange(1000, mp4.size))) {
        "${open.statusCode()} ${open.h("Content-Range")} ${open.body().size}"
    }
    check("mp4 mid-file type from entry mime", open.h("Content-Type") == "video/mp4") { "${open.h("Content-Type")}" }
    val zero = get(prog.entryRelayUrl, "GET", "Range" to "bytes=0-")
    check("mp4 bytes=0-", zero.statusCode() == 206 && zero.h("Content-Range") == "bytes 0-299999/300000" && zero.body().size == mp4.size) { "${zero.statusCode()} ${zero.h("Content-Range")}" }
    val closed = get(prog.entryRelayUrl, "GET", "Range" to "bytes=100-199")
    check("mp4 closed range", closed.statusCode() == 206 && closed.body().contentEquals(mp4.copyOfRange(100, 200)) && closed.h("Content-Length") == "100") { "${closed.statusCode()} ${closed.h("Content-Range")}" }
    val tail = get(prog.entryRelayUrl, "GET", "Range" to "bytes=299990-")
    check("mp4 tail", tail.statusCode() == 206 && tail.body().size == 10 && tail.h("Content-Range") == "bytes 299990-299999/300000")
    val past = get(prog.entryRelayUrl, "GET", "Range" to "bytes=300000-")
    check("mp4 at end is 416", past.statusCode() == 416) { "${past.statusCode()}" }
    val beyond = get(prog.entryRelayUrl, "GET", "Range" to "bytes=900000-")
    check("mp4 beyond end is 416", beyond.statusCode() == 416) { "${beyond.statusCode()}" }
    val headMp4 = get(prog.entryRelayUrl, "HEAD")
    check("mp4 HEAD", headMp4.statusCode() == 200 && headMp4.body().isEmpty() && headMp4.h("Content-Length")?.toInt() == mp4.size)

    val chunked = server.openSession("$base/chunked.mp4", "video/mp4", upstream, null)
    val c0 = get(chunked.entryRelayUrl, "GET", "Range" to "bytes=0-")
    check("unknown length from 0 is 200 close-delimited", c0.statusCode() == 200 && c0.body().contentEquals(mp4) && c0.h("Content-Length") == null) { "${c0.statusCode()} len=${c0.h("Content-Length")} body=${c0.body().size}" }
    val c1 = get(chunked.entryRelayUrl, "GET", "Range" to "bytes=500-")
    check("unknown length mid is 502 err=-3", c1.statusCode() == 502 && chunked.lastError == -3) { "${c1.statusCode()} ${chunked.lastError}" }
    val empty = server.openSession("$base/empty.bin", "video/mp4", upstream, null)
    val em = get(empty.entryRelayUrl)
    check("empty body", em.statusCode() == 200 && em.body().isEmpty())

    println("\n[5] http: rejection / errors")
    val tampered = vUris[0].let { u ->
        val dot = u.lastIndexOf('.', u.lastIndexOf('/') - 1)
        val ch = if (u[dot + 1] == 'A') 'B' else 'A'
        u.substring(0, dot + 1) + ch + u.substring(dot + 2)
    }
    check("tampered signature 404", get(tampered).statusCode() == 404) { tampered }
    val crossToken = vUris[0].replace(hls.token, prog.token)
    check("signature bound to token", get(crossToken).statusCode() == 404)
    check("unknown token 404", get(vUris[0].replace(hls.token, "0".repeat(32))).statusCode() == 404)
    check("root 404", get("http://${server.host}:${server.port}/").statusCode() == 404)
    check("garbage path 404", get("http://${server.host}:${server.port}/r/${hls.token}/zzz").statusCode() == 404)
    val post = client.send(HttpRequest.newBuilder(URI(vUris[0])).POST(HttpRequest.BodyPublishers.ofString("x")).build(), HttpResponse.BodyHandlers.ofByteArray())
    check("POST 405", post.statusCode() == 405) { "${post.statusCode()}" }
    val opt = get(vUris[0], "OPTIONS", "Access-Control-Request-Headers" to "range", "Access-Control-Request-Private-Network" to "true")
    check("OPTIONS 204", opt.statusCode() == 204) { "${opt.statusCode()}" }
    check("OPTIONS headers", opt.h("Access-Control-Allow-Origin") == "*" && opt.h("Access-Control-Allow-Headers") == "range" && opt.h("Access-Control-Allow-Private-Network") == "true" && (opt.h("Access-Control-Allow-Methods") ?: "").contains("GET"))

    val bad = server.openSession("$base/forbidden.m3u8", "application/vnd.apple.mpegurl", upstream, null)
    val b403 = get(bad.entryRelayUrl)
    check("upstream 403 passes through", b403.statusCode() == 403 && b403.h("Access-Control-Allow-Origin") == "*") { "${b403.statusCode()}" }
    check("stats after 403", server.stats(bad.token) == "req=1 err=403 conn=1") { server.stats(bad.token) }
    check("request count after 403", server.requests(bad.token) == 1) { "${server.requests(bad.token)}" }
    val broke = server.openSession("$base/broken.mp4", "video/mp4", upstream, null)
    check("upstream io is 502", get(broke.entryRelayUrl).statusCode() == 502 && broke.lastError == -1)
    val missing = server.openSession("$base/nope.mp4", "video/mp4", upstream, null)
    check("upstream 404 passes through", get(missing.entryRelayUrl).statusCode() == 404)
    check("stats unknown token", server.stats("nope") == "req=? err=?") { server.stats("nope") }
    check("request count unknown token", server.requests("nope") == -1)
    check("hls entry name for extension-less url", server.openSession("https://p.example/stream/m3u8/eyJ0.aa.bb", "application/vnd.apple.mpegurl", upstream, null).entryRelayUrl.endsWith("/index.m3u8"))
    // Seven sessions opened so far with a cap of four: the first ones are gone.
    check("oldest session evicted", get(hls.entryRelayUrl).statusCode() == 404)

    println("\n[6] raw sockets")
    fun raw(payload: String): String = Socket(server.host, server.port).use { s ->
        s.soTimeout = 5000
        // The server may hang up on an oversize head before we finish writing.
        runCatching {
            s.getOutputStream().write(payload.toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().flush()
            s.shutdownOutput()
        }
        runCatching { String(s.getInputStream().readBytes(), Charsets.ISO_8859_1) }.getOrDefault("<reset>")
    }
    check("garbage request closes quietly", raw("hello\r\n\r\n").let { it.isEmpty() || it.startsWith("HTTP/1.1 4") }) { raw("hello\r\n\r\n") }
    check("empty connection closes quietly", raw("").isEmpty())
    val rawSession = server.openSession("$base/file.mp4", "video/mp4", upstream, null)
    val rawOk = raw("GET ${URI(rawSession.entryRelayUrl).rawPath} HTTP/1.1\nHost: x\nRange: bytes=0-9\n\n")
    check("bare LF request served", rawOk.startsWith("HTTP/1.1 206") && rawOk.contains("Connection: close", ignoreCase = true)) { rawOk.take(200) }
    check("response head well formed", rawOk.substringBefore("\r\n\r\n").lines().drop(1).all { it.contains(": ") }) { rawOk.take(300) }
    val huge = raw("GET /" + "a".repeat(40_000) + " HTTP/1.1\r\n\r\n")
    check("oversize head rejected", !huge.startsWith("HTTP/1.1 2")) { huge.take(80) }
    // "The TV never reached the phone" has to be told apart from "it arrived and
    // was turned away": req counts valid requests, conn every connection.
    val quiet = server.openSession("$base/file.mp4", "video/mp4", upstream, null)
    check("untouched session reads req=0 conn=0", server.stats(quiet.token) == "req=0 err=0 conn=0") { server.stats(quiet.token) }
    check("untouched session has no requests", server.requests(quiet.token) == 0)
    raw("GET / HTTP/1.1\r\n\r\n")
    check("turned-away connection counts as conn only", server.stats(quiet.token) == "req=0 err=0 conn=1") { server.stats(quiet.token) }
    raw("")
    check("silent connection counts as conn", server.stats(quiet.token) == "req=0 err=0 conn=2") { server.stats(quiet.token) }
    check("still no valid request", server.requests(quiet.token) == 0)

    println("\n[7] concurrency")
    val fresh = server.openSession("$base/file.mp4", "video/mp4", upstream, null)
    val futures = (0 until 24).map { i ->
        CompletableFuture.supplyAsync {
            val from = i * 1000
            val r = get(fresh.entryRelayUrl, "GET", "Range" to "bytes=$from-${from + 49_999}")
            r.statusCode() == 206 && r.body().contentEquals(mp4.copyOfRange(from, from + 50_000))
        }
    }
    check("24 parallel ranged reads", futures.all { it.get() })
    check("request counter", fresh.requests.get() == 24) { "${fresh.requests.get()}" }
    check("lastRequestAt moved", server.lastRequestAt > 0)

    println("\n[8] lifecycle")
    server.stop()
    server.stop()
    check("stopped", !server.isRunning)
    check("refuses after stop", runCatching { get(fresh.entryRelayUrl) }.isFailure)
    check("log never contains a query token", logs.none { it.contains("token=") || it.contains("sig=zzz") }) { logs.filter { it.contains("token=") || it.contains("sig=") }.toString() }
    println("\nlog lines: ${logs.size}")
    logs.take(40).forEach { println("    $it") }

    println("\n$checks checks, $failures failed")
    exitProcess(if (failures == 0) 0 else 1)
}
