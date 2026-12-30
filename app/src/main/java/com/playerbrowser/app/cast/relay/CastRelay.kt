package com.playerbrowser.app.cast.relay

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.UriUtil
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import com.playerbrowser.app.network.DebugLog
import com.playerbrowser.app.player.DownloadCenter
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.Executors

/**
 * Lets the receiver download through the phone: the phone reads the download
 * cache first and fetches the rest upstream with the page's headers, which a
 * Cast receiver fetching the original address itself cannot send.
 */
@UnstableApi
object CastRelay {

    private const val TAG = "CastRelay"
    private val CONTENT_RANGE = Regex("""bytes \d+-(\d+)/""")

    data class HeaderSet(val referer: String?, val origin: String?, val userAgent: String?)

    data class Request(val url: String, val mime: String, val headerSets: List<HeaderSet>)

    sealed class Prepared {
        class Ready(val relayUrl: String, val token: String) : Prepared()
        class Failed(val code: String) : Prepared()
    }

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "cast-relay-prepare").apply { isDaemon = true }
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val serverLock = Any()
    @Volatile private var server: RelayServer? = null

    /** Works on a background thread; [onDone] runs on the main thread. */
    fun prepare(context: Context, request: Request, onDone: (Prepared) -> Unit) {
        val app = context.applicationContext
        executor.execute {
            val result = runCatching { prepareBlocking(app, request) }.getOrElse {
                DebugLog.w(TAG, "prepare crashed: ${it.javaClass.simpleName}")
                Prepared.Failed("crash")
            }
            mainHandler.post { onDone(result) }
        }
    }

    /** Stops the server; safe when not running. */
    fun stop() {
        synchronized(serverLock) {
            server?.stop()
            server = null
        }
    }

    fun stats(token: String?): String {
        if (token == null) return ""
        return server?.stats(token).orEmpty()
    }

    /** Valid requests the TV has made for this session; -1 when it is unknown. */
    fun requests(token: String?): Int {
        if (token == null) return -1
        return server?.requests(token) ?: -1
    }

    fun lastRequestAt(): Long = server?.lastRequestAt ?: 0L

    private fun prepareBlocking(context: Context, request: Request): Prepared {
        val address = lanAddress(context) ?: return Prepared.Failed("noip")
        // Probe before involving the TV, walking the header sets on a refusal.
        val headerSets = request.headerSets.ifEmpty { listOf(HeaderSet(null, null, null)) }
        var chosen: RelayUpstream? = null
        var lastCode = 0
        for (headers in headerSets) {
            val upstream = upstreamFor(context, headers)
            try {
                upstream.open(request.url, 0L, -1L).use { it.read(ByteArray(1024), 0, 1024) }
                chosen = upstream
                break
            } catch (e: RelayHttpException) {
                if (e.code != 401 && e.code != 403 && e.code != 410) {
                    return Prepared.Failed("src:${e.code}")
                }
                lastCode = e.code
            } catch (e: IOException) {
                return Prepared.Failed("src:io")
            }
        }
        val upstream = chosen ?: return Prepared.Failed("src:$lastCode")

        // A downloaded HLS video holds one rendition; offer the TV only that one.
        val keys = DownloadCenter.streamKeysFor(context, request.url)
        val filter = if (keys.isEmpty()) {
            null
        } else {
            VariantFilter(
                variants = keys.filter { it.groupIndex == 0 }.map { it.streamIndex }.toSet(),
                audios = keys.filter { it.groupIndex == 1 }.map { it.streamIndex }.toSet()
            )
        }

        // The server is taken only now, and under the lock: the probe above can last
        // many seconds, and a stop() meanwhile (an earlier cast falling back to a
        // direct load) would leave this session on a dead server.
        val session = try {
            synchronized(serverLock) {
                freshServerOn(address).openSession(request.url, request.mime, upstream, filter)
            }
        } catch (e: IOException) {
            return Prepared.Failed("bind")
        }
        return Prepared.Ready(session.entryRelayUrl, session.token)
    }

    // A new server (and port) for every cast. A cast replaces whatever the TV was
    // playing, so the previous sessions are of no further use. v1.3.114: a TV that
    // could not reach the relay at all ("[relay req=0]") was cured by reconnecting;
    // the cause was never established, and restarting the server is the part of a
    // reconnect that happens on the phone - so every cast now gets that part.
    private fun freshServerOn(address: Inet4Address): RelayServer = synchronized(serverLock) {
        server?.stop()
        server = null
        // Media3's resolver on purpose: the download cache is keyed by the exact
        // strings it produces, so another resolver would miss cached segments.
        val created = RelayServer(
            address,
            { base, reference -> UriUtil.resolve(base, reference) },
            { DebugLog.d(TAG, it) }
        )
        created.start()
        // Counts as activity: the service's watchdog reads this, and a new server
        // starting at 0 would look idle since the service itself was started.
        created.lastRequestAt = System.currentTimeMillis()
        server = created
        created
    }

    // The phone's IPv4 address on Wi-Fi or Ethernet; a VPN network does not count.
    @Suppress("DEPRECATION")
    private fun lanAddress(context: Context): Inet4Address? {
        val connectivity =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return null
        for (network in connectivity.allNetworks) {
            val capabilities = connectivity.getNetworkCapabilities(network) ?: continue
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            ) {
                continue
            }
            val address = connectivity.getLinkProperties(network)?.linkAddresses
                ?.map { it.address }
                ?.filterIsInstance<Inet4Address>()
                ?.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            if (address != null) return address
        }
        return null
    }

    private fun upstreamFor(context: Context, headers: HeaderSet): RelayUpstream {
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(15_000)
        headers.userAgent?.takeIf { it.isNotBlank() }?.let { http.setUserAgent(it) }
        val resolver = ResolvingDataSource.Resolver { spec ->
            val extra = HashMap<String, String>()
            headers.referer?.takeIf { it.isNotBlank() }?.let { extra["Referer"] = it }
            headers.origin?.takeIf { it.isNotBlank() }?.let { extra["Origin"] = it }
            // Live cookie per request, like the downloader.
            runCatching { CookieManager.getInstance().getCookie(spec.uri.toString()) }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { extra["Cookie"] = it }
            if (extra.isEmpty()) spec else spec.withAdditionalHeaders(extra)
        }
        // Read-only cache view: the download cache has no evictor.
        val factory = DownloadCenter.playbackDataSourceFactory(
            context, ResolvingDataSource.Factory(http, resolver)
        )
        return object : RelayUpstream {
            override fun open(url: String, position: Long, length: Long): RelayStream =
                openStream(factory, url, position, length)
        }
    }

    private fun openStream(
        factory: DataSource.Factory,
        url: String,
        position: Long,
        length: Long
    ): RelayStream {
        val source = factory.createDataSource()
        val spec = DataSpec.Builder()
            .setUri(url)
            .setPosition(position)
            .setLength(if (length < 0) C.LENGTH_UNSET.toLong() else length)
            .build()
        val opened = try {
            source.open(spec)
        } catch (e: Exception) {
            runCatching { source.close() }
            val status = generateSequence<Throwable>(e) { it.cause }
                .take(5)
                .filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()
            if (status != null) throw RelayHttpException(status.responseCode)
            throw e
        }
        val resolvedUrl = source.uri?.toString() ?: url
        val type = source.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
            ?.value?.firstOrNull()
        // A bounded request gets its own length echoed back even when the file ends
        // sooner; Content-Range tells how much is really coming.
        val rangeEnd = if (length < 0) null else source.responseHeaders.entries
            .firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }
            ?.value?.firstOrNull()
            ?.let { CONTENT_RANGE.find(it) }?.groupValues?.get(1)?.toLongOrNull()
        val available = when {
            opened == C.LENGTH_UNSET.toLong() -> -1L
            rangeEnd != null && rangeEnd >= position -> minOf(opened, rangeEnd - position + 1)
            else -> opened
        }
        return object : RelayStream {
            override val length: Long = available
            override val finalUrl: String = resolvedUrl
            override val contentType: String? = type
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                source.read(buffer, offset, length)
            override fun close() = source.close()
        }
    }
}
