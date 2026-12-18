package app.zmby.playback

import app.zmby.log.ZLog
import app.zmby.data.StreamBuffer
import app.zmby.data.StreamProfile
import app.zmby.data.StreamDelivery
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.Semaphore
import java.util.concurrent.ConcurrentHashMap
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
    private val buffer: () -> StreamBuffer = { StreamBuffer.Normal },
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

    private class Gate(val limit: StreamRateLimit) {
        val cloud = Semaphore(1, true)
        // Accessed only with the cloud permit held. Leave the first GET and small probes alone.
        private var lastSeek: Long? = null
        fun skipAbandonedSeek(ex: HttpExchange): Boolean {
            if (ex.request.method != "GET") return false
            val range = parseRange(ex.request.header("range")) ?: return false
            if (range.first <= 0 || range.second?.let { it - range.first < 256 * 1024 } == true) return false
            val previous = lastSeek
            if (previous != null) {
                val remaining = 150L - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - previous)
                if (remaining > 0) Thread.sleep(remaining)
            }
            if (ex.peerClosed()) return true
            lastSeek = System.nanoTime()
            return false
        }

        val parallel = Semaphore(2, true)
    }
    private val gates = ConcurrentHashMap<String, Gate>()
    private fun gateFor(server: String) = gates.getOrPut(server) { Gate(StreamRateLimit(now)) }
    internal fun videoLimit(server: String) = gateFor(server).limit

    private val window = Semaphore(1)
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

    internal fun register(upstream: String, fileName: String?, agent: String, cacheDisc: Boolean, onMorePlayFailure: ((String) -> Unit)?, policy: RelayPolicy = STANDARD, initial: InitialRedirect? = null): String =
        register(RelaySession(upstream, agent, onMediaFailure = onMorePlayFailure, cacheDisc = cacheDisc, policy = policy, initial = initial), fileName)

    internal fun register(stream: MorePlayStream, fileName: String?, onFailure: (String) -> Unit = {}, cacheDisc: Boolean = false, policy: RelayPolicy = STANDARD, refresh: (suspend () -> MorePlayStream?)?): String =
        register(RelaySession(stream.url.toString(), userAgent, stream, refresh, onFailure, cacheDisc, policy), fileName)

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
        // Optimized sessions learn the first redirect from the real player request.
        @Volatile var signed: Target? = null
        val disc by lazy { DiscRelayCache() }
    }

    /** One played stream: the Emby URL and the signed link it currently resolves to. */
    private inner class RelaySession(val upstream: String, val agent: String, media: MorePlayStream? = null,
        private val refresh: (suspend () -> MorePlayStream?)? = null,
        val onMediaFailure: ((String) -> Unit)? = null, val cacheDisc: Boolean = false, val policy: RelayPolicy, initial: InitialRedirect? = null) {
        val gate = if (policy.optimized) gateFor(policy.server) else null
        // A redirected player GET starts serialized. Only validated internal slices may fan out.
        val permits get() = when {
            policy.profile == StreamProfile.Cloud || policy.profile == StreamProfile.Auto ||
                gate?.limit?.cautious() == true -> gate?.cloud
            policy.profile.parallel -> gate?.parallel
            else -> null
        }
        private val origin = upstream.toHttpUrl().let { url ->
            policy.origin?.let { url.newBuilder().host(it).build() } ?: url
        }
        val memory = buffer()
        val bufferBytes = bufferedBytes(policy.bitrate, memory)
        @Volatile var parallel = policy.profile.parallel || policy.profile == StreamProfile.Auto
        private var lastDelivery: StreamDelivery? = null

        @Synchronized
        private fun report(delivery: StreamDelivery) {
            if (!policy.automatic || delivery == lastDelivery) return
            lastDelivery = delivery
            policy.report(delivery)
        }

        fun canSplit(response: Response, validated: Boolean): Boolean {
            if (gate?.limit?.cautious() == true) {
                report(StreamDelivery.Limited)
                return false
            }
            if (!parallel) return false
            if (!policy.automatic) return validated
            val decision = VideoDelivery.classify(origin, response, validated)
            report(decision)
            return decision == StreamDelivery.Adaptive
        }

        fun disablePrefetch() {
            if (gate?.limit?.cautious() == true) {
                report(StreamDelivery.Limited)
            } else {
                parallel = false
                report(StreamDelivery.Single)
            }
        }

        fun observe(response: Response) {
            observeStatus(response.code)
            gate?.limit?.observe(response)
            if (response.code == 429) report(StreamDelivery.Limited)
        }

        fun throttled(ex: HttpExchange): Boolean {
            val delay = gate?.limit?.seconds() ?: return false
            if (delay == 0L) return false
            ex.sendHead(429, listOf("Retry-After" to delay.toString(), "Content-Length" to "0"))
            return true
        }

        fun rememberRedirect(t: Target, r: Response) {
            if (!policy.optimized || r.request.method != "GET" || t.media != null || t.signed != null || !r.isSuccessful) return
            var first = r
            while (true) first = first.priorResponse ?: break
            if (!first.isRedirect) return
            val location = first.header("Location")?.let { first.request.url.resolve(it) } ?: return
            val link = ProbeResult(first.code, location.toString(), StreamProbe.maxAge(first.header("Cache-Control")),
                !first.cacheControl.noStore && !first.cacheControl.noCache).initial(now()) ?: return
            t.signed = Target(link.url, true, link.expiresAt, agent)
        }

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
            ?: initial?.let { Target(upstream, false, null, agent).apply { signed = Target(it.url, true, it.expiresAt, agent) } }

        @Synchronized
        fun available(t: Target) = target === t && !closed && !refused

        @Synchronized
        fun current(): Target {
            if (refused) throw IOException("upstream returned 412")
            val t = target
            val expires = t?.signed?.expiresAt ?: t?.expiresAt
            if (t != null && (expires == null || now() < expires)) return t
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
            if (policy.optimized) return Target(upstream, false, null, agent).also { target = it }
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
        if (session.throttled(ex)) return
        val permits = session.permits
        if (permits != null) {
            val started = System.nanoTime()
            while (!permits.tryAcquire(100, TimeUnit.MILLISECONDS)) {
                if (ex.peerClosed() || session.throttled(ex)) return
                if (System.nanoTime() - started > TimeUnit.SECONDS.toNanos(8)) {
                    return ex.sendHead(503, listOf("Content-Length" to "0", "Retry-After" to "1"))
                }
            }
        }
        try {
            if (permits != null && permits === session.gate?.cloud && session.gate.skipAbandonedSeek(ex)) return
            if (!session.throttled(ex)) forward(ex, id, session)
        } finally {
            permits?.release()
        }
    }

    private fun forward(ex: HttpExchange, id: String, session: RelaySession) {
        val req = ex.request
        val opened = mutableListOf<Call>()
        try {
            val range = parseRange(req.header("range"))
            ZLog.d(TAG, "player ${req.method} ${req.header("range") ?: "(no range)"} on $id")

            fun cannotOpen(message: String) {
                if (session.throttled(ex)) return
                if (session.refused) ex.sendHead(412, listOf("Content-Length" to "0"))
                else ex.sendText(502, message)
            }

            var target = try {
                session.current()
            } catch (e: IOException) {
                ZLog.w(TAG, "cannot resolve stream: ${e.javaClass.simpleName}")
                return cannotOpen("cannot resolve stream\n")
            }
            val exact = target.media != null || session.cacheDisc || session.policy.optimized
            val rangeHeader = if (exact) req.header("range") else range?.let { "bytes=${it.first}-${it.second ?: ""}" }
            val method = if (exact) req.method else "GET"
            val conditions = if (session.cacheDisc || session.policy.optimized) req.headers.filterKeys { it in CACHE_REQUEST_HEADERS } else emptyMap()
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
                    if (r.code == 429 && session.throttled(ex)) return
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
                val validated = if (session.parallel && conditions.isEmpty() && rangeHeader?.contains(',') != true)
                    ByteWindow.initial(r, rangeHeader) else null
                val canSplit = conditions.isEmpty() && session.canSplit(r, validated != null)
                val reader = validated?.takeIf { canSplit }?.let { RangePrefetch(session.policy, session.memory) }
                var sent = if (validated != null && reader != null && reader.eligible(validated) && window.tryAcquire()) {
                    try {
                        ZLog.d(TAG, "parallel range read, budget=${session.memory.mib} MiB")
                        val origin = calls[r]
                        reader.stream(validated, ex.output, initial = { copy(r, ex, it) },
                            switch = { origin?.cancel(); r.close() }, disconnected = ex::peerClosed,
                            request = { part ->
                                val expiry = target.signed?.expiresAt ?: target.expiresAt
                                if (!session.available(target) || !session.parallel || (expiry != null && now() >= expiry) ||
                                    (session.gate?.limit?.seconds() ?: 0) > 0) null
                                else {
                                    // Split only this active GET at its final URL. A later player request
                                    // still resolves no-store redirects afresh. Never copy origin headers.
                                    val source = if (session.policy.automatic && target.media == null)
                                        Target(r.request.url.toString(), false, expiry, target.agent) else target
                                    newCall(source, "bytes=${part.first}-${part.last}", "GET", mapOf("If-Range" to part.etag))
                                }
                            },
                            track = session::track, release = session::untrack, observe = { response ->
                                session.observe(response)
                                session.canSplit(response, ByteWindow.from(response) != null)
                            },
                            disable = {
                                session.disablePrefetch()
                                ZLog.d(TAG, "range prefetch stopped, staying on one connection")
                            })
                    } finally { window.release() }
                } else if (session.policy.profile.preferRelay && expected != null && expected >= 1024 * 1024 &&
                    r.body != null && window.tryAcquire()) {
                    try {
                        ZLog.d(TAG, "single stream buffer=${session.bufferBytes} bytes")
                        StreamBuffering(session.bufferBytes).stream(r.body!!.byteStream(), ex) { calls[r]?.cancel() }
                    } finally { window.release() }
                } else copy(r, ex)
                // A short body is not the whole range: continue from where it stopped.
                var resumes = 0
                while (expected != null && sent < expected && resumes < MAX_RESUMES) {
                    if ((session.gate?.limit?.seconds() ?: 0) > 0) break
                    resumes++
                    val initialOffset = r.header("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull()
                    val from = (initialOffset ?: if (r.code == 200) 0L else range?.first ?: 0L) + sent
                    val to = if (r.code == 200) expected - 1 else contentRangeEnd(r.header("Content-Range")) ?: range?.second
                    ZLog.w(TAG, "upstream body ended at $sent of $expected bytes; resuming at $from (try $resumes)")
                    if (now() >= (target.signed?.expiresAt ?: target.expiresAt ?: Long.MAX_VALUE)) target = session.current()
                    var next = open(session, opened, target, "bytes=$from-${to ?: ""}")
                    if (next == null || next.code in RETRYABLE) {
                        next?.close()
                        target = runCatching { session.replace(target, "resume answered ${next?.code ?: "nothing"}") }.getOrNull() ?: run { reportDenied(next); null } ?: break
                        next = open(session, opened, target, "bytes=$from-${to ?: ""}") ?: break
                    }
                    next.use { n ->
                        reportDenied(n)
                        if (n.code != 206 || (session.policy.optimized && n.header("Content-Range")?.startsWith("bytes $from-") != true) ||
                            (validated != null && ByteWindow.from(n) != validated.copy(first = from))) {
                            throw IOException("unexpected continuation")
                        }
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
        if (session.refused || (session.gate?.limit?.seconds() ?: 0) > 0) return null
        if ((session.gate?.limit?.seconds() ?: 0) > 0) return null
        val call = newCall(target, range, method, conditions)
        session.track(call)
        opened.add(call)
        return try {
            call.execute().also {
                session.observe(it)
                session.rememberRedirect(target, it)
                calls[it] = call
            }
        } catch (e: IOException) {
            ZLog.w(TAG, "relay request failed: ${e.javaClass.simpleName}")
            null
        }
    }

    private fun newCall(target: Target, range: String?, method: String, conditions: Map<String, String>): Call {
        val builder = target.media?.request(range, method)?.newBuilder() ?: Request.Builder().url(target.signed?.url ?: target.url).header("User-Agent", target.agent)
            .apply { if (range != null) header("Range", range) }
            .header("Accept-Encoding", "identity")
            .method(method, null)
        val request = builder.apply { conditions.forEach { (k, v) -> header(k, v) } }.build()
        return (if (target.media == null) fetcher else morePlayFetcher).newCall(request)
    }

    /** Copies the body to the player; a player that goes away cancels the upstream request. */
    private fun copy(r: Response, ex: HttpExchange, limit: Long = Long.MAX_VALUE): Long {
        val call: Call? = calls[r]
        val body = r.body ?: return 0
        val buf = ByteArray(BUFFER)
        var total = 0L
        val input = body.byteStream()
        while (total < limit) {
            val n = try {
                input.read(buf, 0, minOf(buf.size.toLong(), limit - total).toInt())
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
        return total
    }

    companion object {
        private val STANDARD = RelayPolicy("", StreamProfile.Standard)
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
