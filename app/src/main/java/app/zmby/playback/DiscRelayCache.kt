package app.zmby.playback

import app.zmby.net.HttpExchange
import okhttp3.Response
import java.io.IOException

/** Short-lived metadata and a single complete tail window for one MorePlay ISO target. */
internal class DiscRelayCache {
    private data class Metadata(val size: Long, val headers: List<Pair<String, String>>)
    private var metadata: Metadata? = null
    private var expires = 0L
    private var tail: ByteArray? = null
    private var tailExpires = 0L
    private var canFill = true

    sealed interface Lookup
    class UpstreamFailure(val response: Response?) : Lookup
    object ChangedEntity : Lookup
    class Reply(val status: Int, private val headers: List<Pair<String, String>>, private val bytes: ByteArray? = null,
        private val offset: Int = 0, private val count: Int = 0) : Lookup {
        fun send(ex: HttpExchange) {
            ex.sendHead(status, headers)
            if (bytes != null) ex.output.write(bytes, offset, count)
        }
    }

    @Synchronized
    fun observe(r: Response, now: Long) {
        val control = r.cacheControl
        val range = contentRange.matchEntire(r.header("Content-Range").orEmpty())
        val length = r.header("Content-Length")?.toLongOrNull()
        val size = when {
            r.code == 200 && r.header("Accept-Ranges").equals("bytes", true) -> length
            r.code == 206 && range != null -> {
                val (first, last, total) = range.groupValues.drop(1).map { it.toLongOrNull() }
                total?.takeIf { first != null && last != null && first <= last && last < it &&
                    (length == null || length == last - first + 1) }
            }
            else -> null
        }
        val date = r.headers.getDate("Date")?.time ?: now
        val originTtl = when {
            control.maxAgeSeconds >= 0 -> control.maxAgeSeconds.toLong()
            r.header("Expires") != null -> ((r.headers.getDate("Expires")?.time ?: date) - date) / 1000
            else -> TTL_SECONDS
        }
        val age = maxOf(0L, (now - date) / 1000, r.header("Age")?.toLongOrNull() ?: 0L)
        val lifetime = (originTtl.coerceAtLeast(0L) - age).coerceIn(0L, TTL_SECONDS)
        val next = if (size != null && size > 0 && !control.noStore && !control.noCache && lifetime > 0 &&
            r.header("Content-Encoding", "identity").equals("identity", true) && r.header("Vary") != "*" &&
            !r.request.cacheControl.noStore) Metadata(size, entityHeaders.mapNotNull { h -> r.header(h)?.let { h to it } }) else null
        if (now >= expires || metadata != next) tail = null
        expires = now + lifetime * 1000
        metadata = next
    }

    /** Only tail misses share a fetch. Each player writes its own slice after releasing this lock. */
    @Synchronized
    fun lookup(method: String, range: String?, clock: () -> Long, accept: (Response) -> Boolean,
        fetch: (String) -> Response?): Lookup? {
        val now = clock()
        val meta = metadata?.takeIf { now < expires } ?: return null
        val common = meta.headers + ("Accept-Ranges" to "bytes")
        if (method == "HEAD") return if (range == null) Reply(200, common + ("Content-Length" to meta.size.toString())) else null
        val spec = singleRange.matchEntire(range ?: return null) ?: return null
        val (a, b) = spec.destructured
        val first = if (a.isEmpty()) {
            val suffix = b.toLongOrNull()?.takeIf { it > 0 } ?: return null
            (meta.size - suffix).coerceAtLeast(0)
        } else a.toLongOrNull() ?: return null
        val last = if (a.isEmpty() || b.isEmpty()) meta.size - 1 else
            (b.toLongOrNull() ?: return null).coerceAtMost(meta.size - 1)
        val base = (meta.size - WINDOW).coerceAtLeast(0)
        if (first < base || first > last) return null
        var bytes = tail?.takeIf { now < tailExpires }
        var headers = common
        if (bytes == null) {
            // Never expand a tiny probe into a megabyte transfer. Only fill on a substantial read to EOF.
            if (!canFill || last != meta.size - 1 || last - first + 1 < WINDOW / 4) return null
            val upstream = fetch("bytes=$base-$last") ?: return UpstreamFailure(null)
            if (!upstream.isSuccessful && upstream.code != 416) return UpstreamFailure(upstream)
            upstream.use { r ->
                val expected = (meta.size - base).toInt()
                if (r.code != 206 || r.header("Content-Range") != "bytes $base-$last/${meta.size}" ||
                    !r.header("Content-Encoding", "identity").equals("identity", true) ||
                    r.header("Content-Length")?.let { it.toLongOrNull() != expected.toLong() } == true) {
                    canFill = false
                    return null
                }
                // Bound reads even if the origin sends a chunked response with the wrong size.
                val source = r.body?.source() ?: return null
                bytes = try {
                    source.readByteArray(expected.toLong()).takeIf { source.exhausted() }
                } catch (_: IOException) { null }
                if (bytes == null) {
                    canFill = false
                    return null
                }
                if (!accept(r)) return ChangedEntity
                observe(r, clock())
                headers = entityHeaders.mapNotNull { h -> r.header(h)?.let { h to it } } + ("Accept-Ranges" to "bytes")
                if (metadata != null) {
                    tail = bytes
                    tailExpires = expires
                }
            }
        }
        val count = (last - first + 1).toInt()
        return Reply(206, headers + listOf("Content-Range" to "bytes $first-$last/${meta.size}", "Content-Length" to count.toString()),
            bytes, (first - base).toInt(), count)
    }

    private companion object {
        const val WINDOW = 1024 * 1024
        const val TTL_SECONDS = 30L
        val singleRange = Regex("bytes=(\\d*)-(\\d*)", RegexOption.IGNORE_CASE)
        val contentRange = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        val entityHeaders = listOf("Content-Type", "ETag", "Last-Modified")
    }
}
