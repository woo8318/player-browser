package com.playerbrowser.app.cast.relay

// Rewrites an HLS playlist so every URI points back at the phone. Pure JVM.

// Indexes to keep, numbered the way Media3 numbers them in a download's stream keys.
internal data class VariantFilter(val variants: Set<Int>, val audios: Set<Int>)

internal object HlsRelayRewriter {
    private val URI_ATTRIBUTE = Regex("URI=\"([^\"]*)\"")
    private val TYPE_AUDIO = Regex("(^|[:,])TYPE=AUDIO(,|$)")
    private const val TAG_HEADER = "#EXTM3U"
    private const val TAG_STREAM_INF = "#EXT-X-STREAM-INF"
    private const val TAG_MEDIA = "#EXT-X-MEDIA:"
    private const val TAG_I_FRAME = "#EXT-X-I-FRAME-STREAM-INF"

    fun looksLikePlaylist(head: ByteArray, length: Int): Boolean {
        val n = minOf(length, head.size)
        var i = 0
        if (n >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() &&
            head[2] == 0xBF.toByte()
        ) {
            i = 3
        }
        while (i < n) {
            val c = head[i].toInt().toChar()
            if (c != ' ' && c != '\t' && c != '\r' && c != '\n') break
            i++
        }
        if (n - i < TAG_HEADER.length) return false
        return TAG_HEADER.indices.all { head[i + it] == TAG_HEADER[it].code.toByte() }
    }

    fun rewrite(
        text: String,
        baseUrl: String,
        filter: VariantFilter?,
        resolve: (base: String, reference: String) -> String,
        map: (absoluteUrl: String) -> String
    ): String {
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        val dropped = if (filter == null) {
            emptySet<Int>()
        } else {
            droppedLines(lines, baseUrl, filter, resolve)
        }
        return lines.indices
            .filter { it !in dropped }
            .joinToString("\n") { rewriteLine(lines[it], baseUrl, resolve, map) }
    }

    // Line indexes the variant filter removes; empty for anything but a master playlist.
    private fun droppedLines(
        lines: List<String>,
        baseUrl: String,
        filter: VariantFilter,
        resolve: (base: String, reference: String) -> String
    ): Set<Int> {
        if (lines.none { it.trim().startsWith(TAG_STREAM_INF) }) return emptySet()
        val dropped = HashSet<Int>()
        // Media3 keeps one variant list for #EXT-X-STREAM-INF and
        // #EXT-X-I-FRAME-STREAM-INF alike, in file order, de-duplicated by URL
        // (HlsPlaylistParser.parseMultivariantPlaylist). A download's
        // StreamKey.streamIndex points into that list, so an I-frame entry must
        // take a number here too or every variant after it is off by one.
        val variantUrls = HashMap<String, Int>()
        var audioIndex = 0
        var keptVariants = 0
        for (i in lines.indices) {
            val line = lines[i].trim()
            if (line.startsWith(TAG_STREAM_INF)) {
                var j = i + 1
                while (j < lines.size && (lines[j].isBlank() || lines[j].trim().startsWith("#"))) j++
                if (j >= lines.size) continue
                val reference = lines[j].trim()
                val url = runCatching { resolve(baseUrl, reference) }.getOrDefault(reference)
                val index = variantUrls.getOrPut(url) { variantUrls.size }
                if (filter.variants.isNotEmpty() && index !in filter.variants) {
                    for (k in i..j) dropped.add(k)
                } else {
                    keptVariants++
                }
            } else if (line.startsWith(TAG_I_FRAME)) {
                val reference = URI_ATTRIBUTE.find(line)?.groupValues?.get(1)
                if (reference == null) {
                    dropped.add(i)
                    continue
                }
                val url = runCatching { resolve(baseUrl, reference) }.getOrDefault(reference)
                val index = variantUrls.getOrPut(url) { variantUrls.size }
                // Trick-play only: kept when the download chose it, never counted
                // as something the TV can play on its own.
                if (filter.variants.isEmpty() || index !in filter.variants) dropped.add(i)
            } else if (line.startsWith(TAG_MEDIA) && TYPE_AUDIO.containsMatchIn(line) &&
                URI_ATTRIBUTE.containsMatchIn(line)
            ) {
                val index = audioIndex++
                if (filter.audios.isNotEmpty() && index !in filter.audios) dropped.add(i)
            }
        }
        // Nothing left to play: the playlist changed since the download, so keep all.
        return if (keptVariants == 0) emptySet() else dropped
    }

    private fun rewriteLine(
        line: String,
        baseUrl: String,
        resolve: (base: String, reference: String) -> String,
        map: (absoluteUrl: String) -> String
    ): String {
        if (line.isBlank()) return line
        if (line.trim().startsWith("#")) {
            val value = URI_ATTRIBUTE.find(line)?.groups?.get(1) ?: return line
            val mapped = mapReference(value.value, baseUrl, resolve, map) ?: return line
            return line.replaceRange(value.range, mapped)
        }
        return mapReference(line.trim(), baseUrl, resolve, map) ?: line
    }

    // Null when the reference has to stay as it is (data:, skd:, unresolvable).
    private fun mapReference(
        reference: String,
        baseUrl: String,
        resolve: (base: String, reference: String) -> String,
        map: (absoluteUrl: String) -> String
    ): String? {
        val absolute = runCatching { resolve(baseUrl, reference) }.getOrNull() ?: return null
        val isHttp = absolute.startsWith("http://", ignoreCase = true) ||
            absolute.startsWith("https://", ignoreCase = true)
        return if (isHttp) map(absolute) else null
    }
}
