package app.zmby.playback

import app.zmby.net.HttpExchange
import app.zmby.net.MiniHttpServer
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

internal class MappedPlaybackError(message: String) : IOException(message)

/**
 * A playback-scoped, loopback-only view of a file or a contiguous region inside it.
 * The upstream is a fixed WebDAV GET or an existing StreamRelay session. Credentials
 * never enter a player URL, and player-supplied paths and headers cannot change the target.
 */
internal class RangeFile(private val request: Request, private val http: OkHttpClient = direct) : Closeable {
    private val calls = ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    private var server: MiniHttpServer? = null
    private var size = 0L

    private fun <T> range(first: Long, last: Long, use: (Response) -> T): T {
        val call = http.newCall(request.newBuilder().header("Range", "bytes=$first-$last")
            .header("Accept-Encoding", "identity").build())
        calls.add(call)
        try {
            if (closed) throw IOException()
            call.execute().use { response ->
                if (response.code != 206) throw MappedPlaybackError(when (response.code) {
                    401, 403 -> "WebDAV 访问被拒绝，请检查账号和读取权限"
                    404 -> "WebDAV 找不到文件，请检查目录映射"
                    else -> "文件不支持分段读取（HTTP ${response.code}）"
                })
                val header = response.header("Content-Range").orEmpty()
                val total = header.substringAfterLast('/').toLongOrNull()
                if (total == null || total <= last || header != "bytes $first-$last/$total" ||
                    size != 0L && total != size || response.header("Content-Encoding", "identity") != "identity") throw IOException()
                if (size == 0L) size = total
                return use(response)
            }
        } finally {
            calls.remove(call)
        }
    }

    private fun read(start: Long, n: Int) = range(start, start + n - 1) { response ->
        (response.body ?: throw IOException()).source().readByteArray(n.toLong())
    }

    fun open(): FileRegion {
        read(0, 1)
        return FileRegion(0, size)
    }

    fun episode(count: Int, index: Int): DiscClip = DiscPlaylist(size, ::read).select(count, index)

    fun serve(region: FileRegion, extension: String): String {
        require(region.length in 1..size && region.offset in 0..size - region.length)
        val ext = extension.lowercase().takeIf { it.matches(Regex("[a-z0-9]{1,10}")) } ?: "bin"
        val path = "/${UUID.randomUUID()}/stream.$ext"
        val local = MiniHttpServer("RangeFile", InetAddress.getByName("127.0.0.1"), listOf(0)) { exchange ->
            try {
                when {
                    closed || exchange.request.target != path -> exchange.sendText(404, "")
                    exchange.request.method !in listOf("HEAD", "GET") -> exchange.sendText(405, "")
                    else -> respond(exchange, region, ext)
                }
            } catch (_: IOException) {
                if (!exchange.responded) exchange.sendText(502, "")
            }
        }
        server = local
        return "http://127.0.0.1:${local.start()}$path"
    }

    private fun respond(exchange: HttpExchange, file: FileRegion, ext: String) {
        val header = exchange.request.header("range")
        val span = if (header == null) 0L until file.length else parse(header, file.length)
            ?: return exchange.sendText(416, "", extra = listOf("Content-Range" to "bytes */${file.length}"))
        val length = span.last - span.first + 1
        val headers = buildList {
            add("Accept-Ranges" to "bytes")
            add("Content-Length" to length.toString())
            add("Content-Type" to if (ext == "m2ts") "video/mp2t" else "application/octet-stream")
            if (header != null) add("Content-Range" to "bytes ${span.first}-${span.last}/${file.length}")
        }
        val code = if (header == null) 200 else 206
        if (exchange.request.method == "HEAD") return exchange.sendHead(code, headers)
        range(file.offset + span.first, file.offset + span.last) { response ->
            exchange.sendHead(code, headers)
            val buffer = ByteArray(65536)
            val input = (response.body ?: throw IOException()).byteStream()
            var remaining = length
            while (remaining > 0 && !closed) {
                val n = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (n <= 0) break
                exchange.output.write(buffer, 0, n)
                remaining -= n
            }
        }
    }

    override fun close() {
        closed = true
        server?.stop()
        calls.forEach { it.cancel() }
    }

    private companion object {
        val direct by lazy {
            OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
                .connectTimeout(8, TimeUnit.SECONDS).readTimeout(20, TimeUnit.SECONDS).build()
        }
        val single = Regex("bytes=([0-9]*)-([0-9]*)", RegexOption.IGNORE_CASE)
        fun parse(value: String, size: Long): LongRange? {
            val (a, b) = single.matchEntire(value.trim())?.destructured ?: return null
            if (a.isEmpty()) {
                val tail = b.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return maxOf(0L, size - tail) until size
            }
            val start = a.toLongOrNull() ?: return null
            val end = if (b.isEmpty()) size - 1 else b.toLongOrNull() ?: return null
            return (start..minOf(end, size - 1)).takeUnless { it.isEmpty() }
        }
    }
}
