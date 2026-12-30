package com.playerbrowser.app.cast.relay

// Minimal HTTP/1.x plumbing for the phone relay. Pure JVM on purpose: no Android
// or project dependencies, so it can be compiled and exercised on a desktop.

// Header names are lowercased; the last occurrence wins.
internal class RelayRequest(val method: String, val path: String, val headers: Map<String, String>)

// end is inclusive; null means open-ended.
internal class ByteRange(val start: Long, val end: Long?)

internal object RelayHttp {
    const val MAX_HEAD_BYTES = 16 * 1024

    private val REQUEST_LINE = Regex("""^(\S+) (\S+) HTTP/1\.\d$""")
    private val RANGE = Regex("""^bytes=(\d+)-(\d*)$""")
    private val ALLOW_HEADERS = Regex("""^[A-Za-z0-9,\- ]{1,256}$""")
    private val NOT_NAME_CHAR = Regex("""[^A-Za-z0-9._\-]""")
    private const val DEFAULT_ALLOW_HEADERS = "Range, Content-Type, Accept-Encoding"
    private const val MAX_NAME = 48

    // Reads one request head, byte by byte, up to the blank line.
    fun readRequest(input: java.io.InputStream): RelayRequest? {
        val buffer = java.io.ByteArrayOutputStream()
        var lineLength = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buffer.write(b)
            if (buffer.size() > MAX_HEAD_BYTES) return null
            if (b == '\n'.code) {
                if (lineLength == 0) break
                lineLength = 0
            } else if (b != '\r'.code) {
                lineLength++
            }
        }
        val lines = String(buffer.toByteArray(), Charsets.ISO_8859_1)
            .split('\n')
            .map { it.removeSuffix("\r") }
        val requestLine = REQUEST_LINE.find(lines.first()) ?: return null
        val headers = HashMap<String, String>()
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            headers[line.substring(0, colon).lowercase()] = line.substring(colon + 1).trim()
        }
        return RelayRequest(requestLine.groupValues[1], requestLine.groupValues[2], headers)
    }

    // Only a single "bytes=a-" / "bytes=a-b" range; anything else is ignored.
    fun parseRange(value: String?): ByteRange? {
        val match = RANGE.find(value?.trim() ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val endText = match.groupValues[2]
        if (endText.isEmpty()) return ByteRange(start, null)
        val end = endText.toLongOrNull() ?: return null
        return if (end < start) null else ByteRange(start, end)
    }

    fun writeHead(out: java.io.OutputStream, status: Int, headers: List<Pair<String, String>>) {
        val all = headers + listOf(
            "Connection" to "close",
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Expose-Headers" to
                "Content-Length, Content-Range, Accept-Ranges, Content-Type"
        )
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(status).append(' ').append(reasonOf(status)).append("\r\n")
        for ((name, value) in all) {
            head.append(name).append(": ")
                .append(value.replace('\r', ' ').replace('\n', ' '))
                .append("\r\n")
        }
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
    }

    private fun reasonOf(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        416 -> "Range Not Satisfiable"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Status"
    }

    fun preflightHeaders(requested: String?): List<Pair<String, String>> {
        val allow = requested
            ?.takeIf { it.isNotBlank() && ALLOW_HEADERS.matches(it) }
            ?: DEFAULT_ALLOW_HEADERS
        return listOf(
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
            "Access-Control-Allow-Headers" to allow,
            "Access-Control-Max-Age" to "600",
            "Access-Control-Allow-Private-Network" to "true",
            "Content-Length" to "0"
        )
    }

    // Content type from the first bytes of a body, null when unrecognised.
    fun sniffContentType(head: ByteArray, length: Int): String? {
        val n = minOf(length, head.size)
        if (n >= 12) {
            val box = String(head, 4, 4, Charsets.ISO_8859_1)
            if (box == "ftyp" || box == "styp" || box == "moof" || box == "moov" || box == "sidx") {
                return "video/mp4"
            }
        }
        if (n >= 4 && head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() &&
            head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte()
        ) {
            return "video/webm"
        }
        val textStart = if (n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() &&
            head[2] == 0xBF.toByte()
        ) 3 else 0
        if (startsWithAscii(head, n, textStart, "WEBVTT")) return "text/vtt"
        if (isTransportStream(head, n)) return "video/mp2t"
        if (startsWithAscii(head, n, 0, "ID3")) return "audio/aac"
        if (n >= 2 && head[0] == 0xFF.toByte() && (head[1].toInt() and 0xF6) == 0xF0) {
            return "audio/aac"
        }
        return null
    }

    private fun startsWithAscii(head: ByteArray, n: Int, from: Int, text: String): Boolean {
        if (n - from < text.length) return false
        return text.indices.all { head[from + it] == text[it].code.toByte() }
    }

    // Sync bytes one packet (188) apart; the scan tolerates junk before the first one.
    private fun isTransportStream(head: ByteArray, n: Int): Boolean {
        val sync = 0x47.toByte()
        if (n >= 377) {
            for (i in 0 until minOf(n - 376, 1024)) {
                if (head[i] == sync && head[i + 188] == sync && head[i + 376] == sync) return true
            }
            return false
        }
        return n >= 189 && head[0] == sync && head[188] == sync
    }

    fun typeByExtension(url: String): String? {
        val name = lastSegment(url)
        val dot = name.lastIndexOf('.')
        if (dot < 0) return null
        return when (name.substring(dot + 1).lowercase()) {
            "m3u8", "m3u" -> "application/vnd.apple.mpegurl"
            "ts" -> "video/mp2t"
            "mp4", "m4v", "m4s", "cmfv" -> "video/mp4"
            "m4a", "cmfa" -> "audio/mp4"
            "aac" -> "audio/aac"
            "mp3" -> "audio/mpeg"
            "webm" -> "video/webm"
            "vtt", "webvtt" -> "text/vtt"
            else -> null
        }
    }

    fun safeName(url: String, fallback: String): String =
        lastSegment(url).replace(NOT_NAME_CHAR, "").take(MAX_NAME).ifEmpty { fallback }

    // Last path segment without query / fragment; empty when the URL has no path.
    private fun lastSegment(url: String): String {
        val bare = url.substringBefore('#').substringBefore('?')
        val scheme = bare.indexOf("://")
        val path = if (scheme < 0) {
            bare
        } else {
            val slash = bare.indexOf('/', scheme + 3)
            if (slash < 0) "" else bare.substring(slash)
        }
        return path.substringAfterLast('/')
    }
}
