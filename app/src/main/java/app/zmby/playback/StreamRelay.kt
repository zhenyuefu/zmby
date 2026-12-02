package app.zmby.playback

import app.zmby.log.ZLog
import app.zmby.net.HttpExchange
import app.zmby.net.MiniHttpServer
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Local forwarding for 302 cloud-drive servers (plan §3.3). The player only ever sees
 * `http://127.0.0.1:<port>/r/<id>/<name>`; the relay asks Emby for the stream without following
 * the redirect, caches the signed link with its `max-age`, re-resolves 30 s before it expires or
 * as soon as the link answers 401/403/410, and streams the bytes through with the server's
 * User-Agent (zmby's, or the official client's for a server that checks it; the player itself can
 * only send `okhttp/4.11.0`).
 *
 * Hard rules from LinPlayer's experience: every player connection fetches on its own (no shared
 * cursor); responses always close the connection; Range / Content-Range / Content-Length /
 * Accept-Ranges pass through, and a short upstream body is resumed rather than passed off as the
 * whole range; idle (per-read) timeouts, not a total timeout; a player that disconnects cancels
 * its upstream request. Confirmed MorePlay ISOs can reuse a bounded in-memory disc tail.
 */
class StreamRelay(
    http: OkHttpClient,
    private val userAgent: String,
    private val now: () -> Long = System::currentTimeMillis,
    // Not getLoopbackAddress(): on Android that is ::1, while the player is given 127.0.0.1.
    bind: InetAddress = InetAddress.getByName("127.0.0.1"),
) {
    /** Asks Emby where the stream is: redirects are the answer, not something to follow. */
    private val resolver = http.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS)
        .build()

    /** Fetches the bytes; a slow link may take long for a large range, so only idle reads time out. */
    private val fetcher = http.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS)
        // Keep OkHttp's route retry: after a connection breaks mid-body its route is postponed, and
        // without retries a single-address link would then never be dialled again.
        .retryOnConnectionFailure(true)
        .build()

    private val morePlayFetcher = MorePlayStream.client(fetcher)

    private val server = MiniHttpServer("relay", bind, listOf(0), accept = { it.isLoopbackAddress }, readTimeoutMs = 30_000) { serve(it) }
    private val sessions = object : LinkedHashMap<String, RelaySession>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RelaySession>): Boolean {
            if (size <= MAX_SESSIONS) return false
            eldest.value.close()
            return true
        }
    }
    private val random = SecureRandom()
    /** The call behind each open upstream response, so a departed player can cancel it. */
    private val calls = java.util.Collections.synchronizedMap(java.util.WeakHashMap<Response, Call>())

    /**
     * Registers [upstream] (an Emby stream URL) and returns the local URL to give the player; Emby and
     * the link it redirects to are asked with [agent].
     */
    fun register(upstream: String, fileName: String?, agent: String = userAgent, onMorePlayFailure: ((String) -> Unit)? = null): String =
        register(upstream, fileName, agent, cacheDisc = false, onMorePlayFailure = onMorePlayFailure)

    internal fun register(upstream: String, fileName: String?, agent: String, cacheDisc: Boolean, onMorePlayFailure: ((String) -> Unit)?): String =
        register(RelaySession(upstream, agent, onMediaFailure = onMorePlayFailure, cacheDisc = cacheDisc), fileName)

    internal fun register(stream: MorePlayStream, fileName: String?, onFailure: (String) -> Unit = {}, cacheDisc: Boolean = false, refresh: (suspend () -> MorePlayStream?)?): String =
        register(RelaySession(stream.url.toString(), userAgent, stream, refresh, onFailure, cacheDisc), fileName)

    private fun register(session: RelaySession, fileName: String?): String {
        val port = server.start()
        val id = ByteArray(8).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        synchronized(sessions) { sessions[id] = session }
        val name = fileName?.replace(Regex("[^\\w.\\-]"), "_")?.takeIf { it.isNotBlank() } ?: "stream"
        ZLog.i(TAG, "relay $id on port $port")
        return "http://127.0.0.1:$port/r/$id/$name"
    }

    /** Revoke only this playback; other sessions and the listening server remain available. */
    fun unregister(url: String) {
        val id = url.substringAfter("/r/", "").substringBefore('/')
        synchronized(sessions) { sessions.remove(id) }?.close()
    }

    fun stop() {
        synchronized(sessions) { sessions.values.forEach { it.close() }; sessions.clear() }
        server.stop()
    }

    private class Target(val url: String, val redirected: Boolean, val expiresAt: Long?, val agent: String, val media: MorePlayStream? = null) {
        val disc by lazy { DiscRelayCache() }
    }

    /** One played stream: the Emby URL and the signed link it currently resolves to. */
    private inner class RelaySession(val upstream: String, val agent: String, media: MorePlayStream? = null,
        private val refresh: (suspend () -> MorePlayStream?)? = null,
        val onMediaFailure: ((String) -> Unit)? = null, val cacheDisc: Boolean = false) {
        @Volatile var refused = false
            private set

        fun observeStatus(code: Int) {
            if (code == 412 && onMediaFailure != null) {
                refused = true
                onMediaFailure.invoke(MorePlayStream.REFUSED)
            }
        }

        private val lifetime = kotlinx.coroutines.Job()
        private var refreshed = false
        private var entity: Entity? = null
        private var deliveredFrom: Target? = null

        @Synchronized
        fun accept(target: Target, response: Response): Boolean {
            if (target.media == null) return true
            if (this.target !== target || closed) return false
            val previous = deliveredFrom
            val stamp = Entity.from(response)
            if (previous != null && previous !== target && (stamp == null || entity != stamp)) return false
            deliveredFrom = target
            if (stamp != null || previous == null) entity = stamp
            return true
        }

        private val activeCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
        @Volatile private var closed = false
        fun track(call: Call) {
            activeCalls.add(call)
            if (closed) call.cancel()
        }
        fun untrack(call: Call) { activeCalls.remove(call) }
        fun close() {
            closed = true
            lifetime.cancel()
            activeCalls.forEach { it.cancel() }
            activeCalls.clear()
        }
        private var target: Target? = media?.let { Target(upstream, false, null, agent, it) }

        @Synchronized
        fun available(t: Target) = target === t && !closed && !refused

        @Synchronized
        fun current(): Target {
            if (refused) throw IOException("upstream returned 412")
            val t = target
            if (t != null && (t.expiresAt == null || now() < t.expiresAt)) return t
            return resolve(if (t == null) "first use" else "link expires soon")
        }

        /** Re-resolves unless another connection already did so after [failed] was handed out. */
        @Synchronized
        fun replace(failed: Target, why: String): Target {
            if (refused) throw IOException("upstream returned 412")
            val t = target
            if (t != null && t !== failed) return t
            if (failed.media != null) {
                if (closed) throw IOException("播放已结束")
                if (refresh == null) return Target(upstream, false, null, agent, failed.media).also { target = it }
                if (refreshed) throw IOException("片源地址已失效")
                refreshed = true
                val updated = kotlinx.coroutines.runBlocking(lifetime) { refresh.invoke() }
                if (updated == null || updated.sameRequest(failed.media) || closed) throw IOException("片源地址未更新")
                return Target(updated.url.toString(), false, null, agent, updated).also { target = it }
            }
            return resolve(why)
        }

        private fun resolve(why: String): Target {
            val request = Request.Builder().url(upstream).header("User-Agent", agent).header("Range", "bytes=0-0").get().build()
            val started = System.nanoTime()
            val call = resolver.newCall(request)
            track(call)
            val t = try { call.execute().use { r ->
                observeStatus(r.code)
                val location = r.header("Location")
                if (r.code in 300..399 && location != null) {
                    val url = r.request.url.resolve(location)?.toString() ?: location
                    val maxAge = StreamProbe.maxAge(r.header("Cache-Control"))
                    // Re-resolve 30 s early; without max-age keep the link until it fails.
                    Target(url, true, maxAge?.let { now() + (it - EARLY_SECONDS).coerceAtLeast(MIN_TTL_SECONDS) * 1000 }, agent)
                } else if (r.isSuccessful) {
                    Target(upstream, false, null, agent)
                } else {
                    throw IOException("upstream answered ${r.code} while resolving")
                }
            } } finally { untrack(call) }
            ZLog.i(
                TAG,
                "resolve ($why): ${if (t.redirected) "302" else "no redirect"}" +
                    "${t.expiresAt?.let { " valid ${(it - now()) / 1000}s" } ?: ""} in ${(System.nanoTime() - started) / 1_000_000}ms",
            )
            target = t
            return t
        }
    }

    private data class Entity(val etag: String, val size: Long) {
        companion object {
            fun from(response: Response): Entity? {
                val etag = response.header("ETag")?.takeIf { it.length >= 2 && it.first() == '"' && it.last() == '"' } ?: return null
                val length = if (response.code == 206) response.header("Content-Range")?.substringAfterLast('/')
                    else response.header("Content-Length")
                return length?.toLongOrNull()?.let { Entity(etag, it) }
            }
        }
    }

    private fun serve(ex: HttpExchange) {
        val req = ex.request
        val id = req.path.removePrefix("/r/").substringBefore('/')
        val session = synchronized(sessions) { sessions[id] }
        if (!req.path.startsWith("/r/") || session == null) return ex.sendText(404, "unknown stream\n")
        if (req.method != "GET" && req.method != "HEAD") return ex.sendText(405, "GET only\n")
        val opened = mutableListOf<Call>()
        try {
            val range = parseRange(req.header("range"))
            ZLog.d(TAG, "player ${req.method} ${req.header("range") ?: "(no range)"} on $id")

            fun cannotOpen(message: String) {
                if (session.refused) ex.sendHead(412, listOf("Content-Length" to "0"))
                else ex.sendText(502, message)
            }

            var target = try {
                session.current()
            } catch (e: IOException) {
                ZLog.w(TAG, "cannot resolve stream: ${e.javaClass.simpleName}")
                return cannotOpen("cannot resolve stream\n")
            }
            val exact = target.media != null || session.cacheDisc
            val rangeHeader = if (exact) req.header("range") else range?.let { "bytes=${it.first}-${it.second ?: ""}" }
            val method = if (exact) req.method else "GET"
            val conditions = if (session.cacheDisc) req.headers.filterKeys { it in CACHE_REQUEST_HEADERS } else emptyMap()
            val cached = if (session.cacheDisc && conditions.isEmpty()) {
                target.disc.lookup(method, rangeHeader, now, { session.accept(target, it) }) { window ->
                    open(session, opened, target, window)
                }
            } else null
            if (cached is DiscRelayCache.Reply) {
                if (!session.available(target)) return cannotOpen("stream no longer available\n")
                return cached.send(ex)
            }
            if (cached == DiscRelayCache.ChangedEntity) {
                session.onMediaFailure?.invoke("更新后的片源无法确认是同一文件，请重新选择版本")
                return ex.sendText(502, "media identity changed\n")
            }
            var response = if (cached is DiscRelayCache.UpstreamFailure) cached.response
                else open(session, opened, target, rangeHeader, method, conditions)
            fun reportDenied(response: Response?) {
                if (response == null || (response.code != 401 && response.code != 403)) return
                val media = target.media ?: return
                val reason = if (MorePlayStream.sameOrigin(media.url, response.request.url))
                    "媒体站点拒绝当前片源的取流请求，请重新获取线路或使用服务端转发"
                else "跳转后的媒体站点拒绝取流，请使用服务端转发或直接面向该站点的播放线路"
                session.onMediaFailure?.invoke(reason)
            }
            if (response == null || response.code in RETRYABLE) {
                response?.close()
                target = runCatching { session.replace(target, "link answered ${response?.code ?: "nothing"}") }.getOrNull()
                    ?: run {
                        if (!session.refused) reportDenied(response)
                        return cannotOpen("cannot resolve stream\n")
                    }
                response = open(session, opened, target, rangeHeader, method, conditions)
                    ?: return cannotOpen("upstream unreachable\n")
            }
            response.use { r ->
                if (r.code !in 200..299) {
                    if (session.cacheDisc) target.disc.observe(r, now())
                    reportDenied(r)
                    ZLog.w(TAG, "upstream answered ${r.code} for ${req.header("range")}")
                    ex.sendHead(r.code, listOf("Content-Length" to "0"))
                    return
                }
                if (req.method != "HEAD" && !session.accept(target, r)) {
                    session.onMediaFailure?.invoke("更新后的片源无法确认是同一文件，请重新选择版本")
                    return ex.sendText(502, "media identity changed\n")
                }
                if (session.cacheDisc) target.disc.observe(r, now())
                val headers = PASS_THROUGH.mapNotNull { h -> r.header(h)?.let { h to it } }
                ex.sendHead(r.code, headers)
                if (req.method == "HEAD") return
                val expected = r.header("Content-Length")?.toLongOrNull()
                var sent = copy(r, ex)
                // A short body is not the whole range: continue from where it stopped.
                var resumes = 0
                while (expected != null && sent < expected && resumes < MAX_RESUMES) {
                    resumes++
                    val initialOffset = r.header("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull()
                    val from = (initialOffset ?: range?.first ?: 0) + sent
                    val to = range?.second ?: contentRangeEnd(r.header("Content-Range"))
                    ZLog.w(TAG, "upstream body ended at $sent of $expected bytes; resuming at $from (try $resumes)")
                    if (now() >= (target.expiresAt ?: Long.MAX_VALUE)) target = session.current()
                    var next = open(session, opened, target, "bytes=$from-${to ?: ""}")
                    if (next == null || next.code in RETRYABLE) {
                        next?.close()
                        target = runCatching { session.replace(target, "resume answered ${next?.code ?: "nothing"}") }.getOrNull() ?: run { reportDenied(next); null } ?: break
                        next = open(session, opened, target, "bytes=$from-${to ?: ""}") ?: break
                    }
                    next.use { n ->
                        reportDenied(n)
                        if (n.code != 206) throw IOException("unexpected continuation")
                        if (target.media != null && (!session.accept(target, n) || n.header("Content-Range")?.startsWith("bytes $from-") != true)) {
                            session.onMediaFailure?.invoke("无法确认片源或续传位置，请重新选择版本")
                            throw IOException("unexpected continuation")
                        }
                        sent += copy(n, ex)
                    }
                }
                if (expected != null && sent < expected) throw IOException("gave up after $sent of $expected bytes")
            }
        } finally {
            opened.forEach { it.cancel(); session.untrack(it) }
        }
    }

    /** Null when the link cannot be reached at all. */
    private fun open(session: RelaySession, opened: MutableList<Call>, target: Target, range: String?, method: String = "GET",
        conditions: Map<String, String> = emptyMap()): Response? {
        if (session.refused) return null
        val builder = target.media?.request(range, method)?.newBuilder() ?: Request.Builder().url(target.url).header("User-Agent", target.agent)
            .apply { if (range != null) header("Range", range) }
            .apply { if (session.cacheDisc) header("Accept-Encoding", "identity") }
            .method(method, null)
        val request = builder.apply { conditions.forEach { (k, v) -> header(k, v) } }.build()
        val call = (if (target.media == null) fetcher else morePlayFetcher).newCall(request)
        session.track(call)
        opened.add(call)
        return try {
            call.execute().also { session.observeStatus(it.code); calls[it] = call }
        } catch (e: IOException) {
            ZLog.w(TAG, "relay request failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Copies the body to the player; a player that goes away cancels the upstream request. */
    private fun copy(r: Response, ex: HttpExchange): Long {
        val call: Call? = calls.remove(r)
        val body = r.body ?: return 0
        val buf = ByteArray(BUFFER)
        var total = 0L
        body.byteStream().use { input ->
            while (true) {
                val n = try {
                    input.read(buf)
                } catch (e: IOException) {
                    // Upstream broke off; the caller resumes if the range is not complete.
                    ZLog.d(TAG, "upstream read failed after $total bytes: ${e.javaClass.simpleName}")
                    return total
                }
                if (n < 0) return total
                try {
                    ex.output.write(buf, 0, n)
                } catch (e: IOException) {
                    call?.cancel()
                    throw e
                }
                total += n
            }
        }
    }

    companion object {
        private const val TAG = "Relay"
        private const val EARLY_SECONDS = 30L
        private const val MIN_TTL_SECONDS = 5L
        private const val MAX_SESSIONS = 16
        private const val MAX_RESUMES = 3
        private const val BUFFER = 64 * 1024
        private val CACHE_REQUEST_HEADERS = setOf("if-match", "if-none-match", "if-range", "if-modified-since", "if-unmodified-since", "cache-control", "pragma")
        private val RETRYABLE = setOf(401, 403, 410)
        private val PASS_THROUGH = listOf("Content-Type", "Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag")

        /** `bytes=a-b` / `bytes=a-` as (a, b?); suffix ranges and multi-ranges are passed as "whole file". */
        fun parseRange(header: String?): Pair<Long, Long?>? {
            val spec = header?.trim()?.removePrefix("bytes=")?.substringBefore(',') ?: return null
            val a = spec.substringBefore('-').trim().toLongOrNull() ?: return null
            val b = spec.substringAfter('-', "").trim().toLongOrNull()
            return a to b
        }

        private fun contentRangeEnd(header: String?): Long? =
            header?.substringAfter(' ')?.substringBefore('/')?.substringAfter('-')?.toLongOrNull()
    }
}
