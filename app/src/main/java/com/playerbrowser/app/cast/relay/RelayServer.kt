package com.playerbrowser.app.cast.relay

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// The LAN-facing HTTP server the receiver downloads from. Pure JVM.

internal class RelayHttpException(val code: Int) : java.io.IOException("upstream HTTP $code")

internal interface RelayStream : java.io.Closeable {
    val length: Long            // bytes readable from the requested position, -1 if unknown
    val finalUrl: String        // after redirects; base for relative playlist URIs
    val contentType: String?    // upstream Content-Type header, if any
    @Throws(java.io.IOException::class)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int   // -1 at end
}

internal interface RelayUpstream {
    /** length = -1 means "to the end". Throws RelayHttpException for an upstream HTTP error status. */
    @Throws(java.io.IOException::class)
    fun open(url: String, position: Long, length: Long): RelayStream
}

internal class RelaySession(
    val token: String, val entryUrl: String, val entryMime: String,
    val upstream: RelayUpstream, val filter: VariantFilter?
) {
    val requests = java.util.concurrent.atomic.AtomicInteger()
    @Volatile var lastError: Int = 0        // 0 none, HTTP status, -1 I/O, -2 playlist too big, -3 ranged read of unknown length
    @Volatile var connectionsAtOpen: Int = 0   // server-wide connection count when this session opened
    @Volatile var sawPlaylist: Boolean = false
    @Volatile var entryRelayUrl: String = ""
    val entryIsHls: Boolean get() = entryMime.contains("mpegurl", ignoreCase = true)
}

internal class RelayServer(
    private val bindAddress: java.net.InetAddress,
    private val resolve: (base: String, reference: String) -> String,
    private val log: (String) -> Unit
) {
    val host: String = bindAddress.hostAddress.orEmpty()
    val port: Int get() = serverSocket?.localPort ?: 0
    val isRunning: Boolean get() = serverSocket?.isClosed == false
    @Volatile var lastRequestAt: Long = 0L

    @Volatile private var serverSocket: ServerSocket? = null
    private var pool: ThreadPoolExecutor? = null
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val sessions = LinkedHashMap<String, RelaySession>()   // guarded by itself
    private val playlistLogs = ConcurrentHashMap<String, AtomicInteger>()
    // Every TCP connection that reached the port, whatever it then asked for.
    private val connections = AtomicInteger()
    @Volatile private var lastLoggedError = 0

    private val random = SecureRandom()
    private val secret = ByteArray(32).also { random.nextBytes(it) }

    @Synchronized
    @Throws(java.io.IOException::class)
    fun start() {
        if (isRunning) return
        // Port 0 = ephemeral. Bound to the LAN address only, never the wildcard.
        val socket = ServerSocket(0, BACKLOG, bindAddress)
        val threadNumber = AtomicInteger()
        val workers = ThreadPoolExecutor(
            0, MAX_WORKERS, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>()
        ) { task ->
            Thread(task, "cast-relay-${threadNumber.incrementAndGet()}").apply { isDaemon = true }
        }
        serverSocket = socket
        pool = workers
        Thread({ acceptLoop(socket, workers) }, "cast-relay-accept")
            .apply { isDaemon = true }
            .start()
        log("server started $host:${socket.localPort}")
    }

    @Synchronized
    fun stop() {
        val socket = serverSocket ?: return
        val stoppedPort = socket.localPort
        serverSocket = null
        runCatching { socket.close() }
        pool?.shutdownNow()
        pool = null
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        synchronized(sessions) { sessions.clear() }
        playlistLogs.clear()
        log("server stopped $host:$stoppedPort")
    }

    fun openSession(
        entryUrl: String,
        entryMime: String,
        upstream: RelayUpstream,
        filter: VariantFilter?
    ): RelaySession {
        val bytes = ByteArray(16).also { random.nextBytes(it) }
        val token = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        val session = RelaySession(token, entryUrl, entryMime, upstream, filter)
        session.connectionsAtOpen = connections.get()
        var name = RelayHttp.safeName(entryUrl, "media")
        // The receiver may go by the extension, so an HLS entry always has one.
        if (session.entryIsHls && !name.endsWith(".m3u8", ignoreCase = true)) name = "index.m3u8"
        session.entryRelayUrl = relayUrl(session, entryUrl, name)
        synchronized(sessions) {
            sessions[token] = session
            while (sessions.size > MAX_SESSIONS) {
                val oldest = sessions.keys.first()
                sessions.remove(oldest)
                playlistLogs.remove(oldest)
            }
        }
        log(
            "session opened host=${hostOf(entryUrl)} hls=${session.entryIsHls} " +
                "filter=${filter != null}"
        )
        return session
    }

    // req = valid requests for this session, conn = connections that reached the
    // port since it opened. "req=0 conn=0" means nothing arrived at all; "req=0"
    // with conn above 0 means something arrived and was turned away.
    fun stats(token: String): String {
        val session = synchronized(sessions) { sessions[token] }
            ?: return "req=? err=?"
        val arrived = connections.get() - session.connectionsAtOpen
        return "req=${session.requests.get()} err=${session.lastError} conn=$arrived"
    }

    /** Valid requests served for the session so far; -1 when the session is unknown. */
    fun requests(token: String): Int =
        synchronized(sessions) { sessions[token] }?.requests?.get() ?: -1

    private fun acceptLoop(server: ServerSocket, workers: ThreadPoolExecutor) {
        while (!server.isClosed) {
            val socket = try {
                server.accept()
            } catch (e: IOException) {
                if (!server.isClosed) {
                    log("accept failed: ${e.javaClass.simpleName}")
                    runCatching { server.close() }
                }
                break
            }
            connections.incrementAndGet()
            sockets.add(socket)
            // stop() may have swept the set between accept() and add().
            if (server.isClosed) {
                discard(socket)
                break
            }
            try {
                workers.execute { handle(socket) }
            } catch (e: RejectedExecutionException) {
                discard(socket)
            }
        }
    }

    private fun discard(socket: Socket) {
        sockets.remove(socket)
        runCatching { socket.close() }
    }

    // One request per connection; every response closes it.
    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val request = RelayHttp.readRequest(input) ?: return
            lastRequestAt = System.currentTimeMillis()
            val out = socket.getOutputStream()
            when (request.method) {
                "OPTIONS" -> RelayHttp.writeHead(
                    out, 204,
                    RelayHttp.preflightHeaders(request.headers["access-control-request-headers"])
                )
                "GET", "HEAD" -> serve(request, out)
                else -> RelayHttp.writeHead(
                    out, 405,
                    listOf("Allow" to "GET, HEAD, OPTIONS", "Content-Length" to "0")
                )
            }
            out.flush()
        } catch (e: IOException) {
            // The receiver dropping the connection is routine (seek, stop).
        } catch (e: Exception) {
            log("request failed: ${e.javaClass.simpleName}")
        } finally {
            discard(socket)
        }
    }

    private fun serve(request: RelayRequest, out: OutputStream) {
        // "", "r", token, payload, name
        val parts = request.path.substringBefore('?').split('/')
        if (parts.size < 4 || parts[0].isNotEmpty() || parts[1] != "r") return fail(out, 404)
        val session = synchronized(sessions) { sessions[parts[2]] } ?: return fail(out, 404)
        val url = verifiedUrl(session, parts[3]) ?: return fail(out, 404)
        if (session.requests.incrementAndGet() == 1) log("TV connected (first request)")

        val range = RelayHttp.parseRange(request.headers["range"])
        val position = range?.start ?: 0L
        val span = range?.end?.let { it - position }
        val length = if (span == null || span == Long.MAX_VALUE) -1L else span + 1

        var stream = openUpstream(session, url, position, length, out) ?: return
        try {
            var head = ByteArray(HEAD_BYTES)
            var count = readHead(session, stream, head, out) ?: return
            if (position == 0L && HlsRelayRewriter.looksLikePlaylist(head, count)) {
                // A playlist is always sent whole, so a bounded read has to be redone.
                if (length >= 0) {
                    runCatching { stream.close() }
                    stream = openUpstream(session, url, 0L, -1L, out) ?: return
                    head = ByteArray(HEAD_BYTES)
                    count = readHead(session, stream, head, out) ?: return
                }
                servePlaylist(request, session, url, stream, head, count, out)
            } else {
                serveBinary(request, session, url, range, stream, head, count, out)
            }
        } finally {
            runCatching { stream.close() }
        }
    }

    private fun openUpstream(
        session: RelaySession,
        url: String,
        position: Long,
        length: Long,
        out: OutputStream
    ): RelayStream? = try {
        session.upstream.open(url, position, length)
    } catch (e: RelayHttpException) {
        session.lastError = e.code
        fail(out, if (e.code in 400..599) e.code else 502)
        null
    } catch (e: IOException) {
        session.lastError = -1
        fail(out, 502)
        null
    }

    // Fills the buffer (or reaches EOF). Null after a 502 has been sent.
    private fun readHead(
        session: RelaySession,
        stream: RelayStream,
        head: ByteArray,
        out: OutputStream
    ): Int? {
        var count = 0
        try {
            while (count < head.size) {
                val read = stream.read(head, count, head.size - count)
                if (read < 0) break
                count += read
            }
        } catch (e: IOException) {
            session.lastError = -1
            fail(out, 502)
            return null
        }
        return count
    }

    private fun servePlaylist(
        request: RelayRequest,
        session: RelaySession,
        url: String,
        stream: RelayStream,
        head: ByteArray,
        count: Int,
        out: OutputStream
    ) {
        val collected = ByteArrayOutputStream()
        collected.write(head, 0, count)
        try {
            val buffer = ByteArray(BUFFER_BYTES)
            while (collected.size() <= MAX_PLAYLIST_BYTES) {
                val read = stream.read(buffer, 0, buffer.size)
                if (read < 0) break
                collected.write(buffer, 0, read)
            }
        } catch (e: IOException) {
            session.lastError = -1
            return fail(out, 502)
        }
        if (collected.size() > MAX_PLAYLIST_BYTES) {
            session.lastError = -2
            return fail(out, 502)
        }
        val text = String(collected.toByteArray(), Charsets.UTF_8).removePrefix("\uFEFF")
        val body = HlsRelayRewriter.rewrite(
            text,
            stream.finalUrl,
            if (url == session.entryUrl) session.filter else null,
            resolve
        ) { absolute -> relayUrl(session, absolute, RelayHttp.safeName(absolute, "media")) }
            .toByteArray(Charsets.UTF_8)
        session.sawPlaylist = true
        val logged = playlistLogs.getOrPut(session.token) { AtomicInteger() }.incrementAndGet()
        if (logged <= MAX_PLAYLIST_LOGS) {
            log("playlist rewritten host=${hostOf(url)} ${collected.size()} -> ${body.size} bytes")
        }
        RelayHttp.writeHead(
            out, 200,
            listOf(
                "Content-Type" to "application/vnd.apple.mpegurl",
                "Content-Length" to body.size.toString(),
                "Cache-Control" to "no-store"
            )
        )
        if (request.method != "HEAD") out.write(body)
    }

    private fun serveBinary(
        request: RelayRequest,
        session: RelaySession,
        url: String,
        range: ByteRange?,
        stream: RelayStream,
        head: ByteArray,
        count: Int,
        out: OutputStream
    ) {
        val position = range?.start ?: 0L
        // A bounded read may claim more than the file holds; a head that came up
        // short has already hit the end, so its size is the real length.
        val remaining = if (range?.end != null && count < head.size && stream.length > count) {
            count.toLong()
        } else {
            stream.length
        }
        val headers = mutableListOf(
            "Content-Type" to contentTypeOf(session, url, position, stream, head, count),
            "Accept-Ranges" to "bytes"
        )
        var status = 200
        var hasBody = true
        if (range == null) {
            if (remaining >= 0) headers.add("Content-Length" to remaining.toString())
        } else if (remaining < 0) {
            // Unknown length from the start: the closing connection marks the end.
            if (position != 0L) {
                session.lastError = -3
                return fail(out, 502)
            }
        } else if (remaining == 0L) {
            status = if (position == 0L) 200 else 416
            hasBody = false
            headers.add("Content-Length" to "0")
        } else {
            status = 206
            val total = if (range.end == null) (position + remaining).toString() else "*"
            headers.add("Content-Range" to "bytes $position-${position + remaining - 1}/$total")
            headers.add("Content-Length" to remaining.toString())
        }
        RelayHttp.writeHead(out, status, headers)
        if (request.method == "HEAD" || !hasBody) return
        out.write(head, 0, count)
        val buffer = ByteArray(BUFFER_BYTES)
        while (true) {
            val read = try {
                stream.read(buffer, 0, buffer.size)
            } catch (e: IOException) {
                // The response is already under way; only the record can change.
                session.lastError = -1
                logError(-1)
                break
            }
            if (read < 0) break
            out.write(buffer, 0, read)
        }
    }

    private fun contentTypeOf(
        session: RelaySession,
        url: String,
        position: Long,
        stream: RelayStream,
        head: ByteArray,
        count: Int
    ): String {
        if (position == 0L) RelayHttp.sniffContentType(head, count)?.let { return it }
        if (url == session.entryUrl && !session.entryIsHls) return session.entryMime
        RelayHttp.typeByExtension(url)?.let { return it }
        val upstreamType = stream.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (upstreamType != null &&
            (upstreamType.startsWith("video/") || upstreamType.startsWith("audio/"))
        ) {
            return upstreamType
        }
        // Encrypted HLS segments cannot be recognised by content; keys are tiny.
        return if (session.sawPlaylist && (stream.length < 0 || stream.length > 64)) {
            "video/mp2t"
        } else {
            "application/octet-stream"
        }
    }

    private fun fail(out: OutputStream, status: Int) {
        logError(status)
        RelayHttp.writeHead(out, status, listOf("Content-Length" to "0"))
    }

    // Consecutive repeats are dropped so segment failures cannot flood the log.
    private fun logError(code: Int) {
        if (code == lastLoggedError) return
        lastLoggedError = code
        log("error response $code")
    }

    private fun relayUrl(session: RelaySession, url: String, name: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val payload = encoder.encodeToString(url.toByteArray(Charsets.UTF_8))
        val signature = encoder.encodeToString(sign(session.token, url))
        return "http://$host:$port/r/${session.token}/$payload.$signature/$name"
    }

    // Without this check anyone on the LAN could use the phone as an open proxy
    // that attaches the user's cookies.
    private fun verifiedUrl(session: RelaySession, payload: String): String? {
        val dot = payload.indexOf('.')
        if (dot < 0) return null
        val decoder = Base64.getUrlDecoder()
        val url: String
        val signature: ByteArray
        try {
            url = String(decoder.decode(payload.substring(0, dot)), Charsets.UTF_8)
            signature = decoder.decode(payload.substring(dot + 1))
        } catch (e: IllegalArgumentException) {
            return null
        }
        if (!MessageDigest.isEqual(sign(session.token, url), signature)) return null
        val isHttp = url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true)
        return if (isHttp) url else null
    }

    private fun sign(token: String, url: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal("$token\n$url".toByteArray(Charsets.UTF_8)).copyOf(16)
    }

    // Logs carry hosts only: stream URLs hold access tokens in their queries.
    private fun hostOf(url: String): String =
        url.substringAfter("://")
            .substringBefore('/')
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('@')

    private companion object {
        const val BACKLOG = 50
        const val MAX_WORKERS = 32
        const val MAX_SESSIONS = 4
        const val SOCKET_TIMEOUT_MS = 15_000
        const val HEAD_BYTES = 4096
        const val BUFFER_BYTES = 64 * 1024
        const val MAX_PLAYLIST_BYTES = 4 * 1024 * 1024
        const val MAX_PLAYLIST_LOGS = 3
    }
}
