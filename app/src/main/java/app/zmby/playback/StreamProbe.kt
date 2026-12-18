package app.zmby.playback

import app.zmby.media.DiscFormat
import app.zmby.media.discPathFormat
import app.zmby.log.ZLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

internal class InitialRedirect(val url: String, val expiresAt: Long)

/** What one `Range: bytes=0-0` request to a stream URL answered (redirects not followed). */
data class ProbeResult(
    val status: Int, val location: String?, val maxAgeSeconds: Long?,
    val reusable: Boolean = true, val elapsedMs: Long = 0,
) {
    internal fun initial(now: Long): InitialRedirect? {
        if (!isRedirect || !reusable) return null
        val url = location?.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val age = maxAgeSeconds ?: 60
        if (age < 5) return null
        return InitialRedirect(url.toString(), now + (age - 30).coerceIn(1, 3600) * 1000)
    }

    val isRedirect: Boolean get() = status in listOf(301, 302, 303, 307, 308) && location != null
    val honorsRange: Boolean get() = status == 206
}

/** A successful HTTP response may still have an opaque filename. */
internal data class DiscInspection(val format: DiscFormat?, val recognized: Boolean = true, val pointerKey: okio.ByteString? = null)

/** The outcome of probing a server's stream URL once. */
data class StreamCheck(
    /** "" or "/emby": the path prefix under which Range requests work. */
    val rangePrefix: String,
    /** Set when the stream URL answers with a redirect (the final video origin is still unknown). */
    val redirect: ProbeResult?,
    val rangeLatencyMs: Long? = null,
)

/**
 * Checks how a server serves streams before the first playback (plan §2.4, §3.3): some reverse
 * proxies only handle Range under `/emby` (at the root they answer 200 with the whole file, so the
 * player cannot seek), and 302 servers redirect the stream to signed cloud-drive links.
 */
class StreamProbe(http: OkHttpClient, private val userAgent: String) {
    private val http = http.newBuilder().followRedirects(false).followSslRedirects(false).build()

    private val discClient = http.newBuilder().followRedirects(true).followSslRedirects(true).cache(null)
        .callTimeout(8, java.util.concurrent.TimeUnit.SECONDS).build()

    private val morePlayClient = MorePlayStream.client(discClient)
    private class Hint(val answer: DiscInspection, val inspectBody: Boolean, val pointer: MorePlayStream?)

    // Only the format and a process-local fingerprint of the pointer enter the version cache.
    internal suspend fun inspectMorePlay(stream: MorePlayStream, previous: DiscInspection? = null, onPointer: (MorePlayStream) -> Unit = {}): DiscInspection? =
        kotlinx.coroutines.withTimeoutOrNull(8_000) {
            val hint = firstRange(stream, allowPointer = true) ?: return@withTimeoutOrNull null
            val target = hint.pointer ?: return@withTimeoutOrNull inspectWindow(stream, hint)
            onPointer(target)
            val key = target.formatCacheKey()
            if (previous?.pointerKey == key && previous.recognized) return@withTimeoutOrNull previous
            val format = discPathFormat(target.url.encodedPath)?.let { DiscInspection(it) }
                ?: firstRange(target, allowPointer = false)?.let { inspectWindow(target, it) }
            (format ?: DiscInspection(null, recognized = false)).copy(pointerKey = key)
        }

    internal suspend fun resolvePointer(stream: MorePlayStream): MorePlayStream? =
        kotlinx.coroutines.withTimeoutOrNull(8_000) { firstRange(stream, allowPointer = true)?.pointer }

    private suspend fun firstRange(stream: MorePlayStream, allowPointer: Boolean): Hint? =
        readRange(stream, if (allowPointer) "bytes=0-4095" else "bytes=0-0") { r ->
            if (!r.isSuccessful) return@readRange null
            val path = r.request.url
            val format = discPathFormat(path.encodedPath) ?: DiscDescriptors.disposition(r.header("Content-Disposition"))
            val extension = path.pathSegments.last().substringAfterLast('.', "").lowercase()
            val opaque = extension !in VIDEO_EXTENSIONS || GATEWAY.containsMatchIn(path.encodedPath)
            val pointer = if (allowPointer) textPointer(stream, r) else null
            Hint(DiscInspection(format, format != null || !opaque), format == null && opaque, pointer)
        }

    /** Accept only a complete, bounded UTF-8 document containing one absolute HTTP(S) URL. */
    private fun textPointer(stream: MorePlayStream, response: okhttp3.Response): MorePlayStream? {
        if (!response.header("Content-Encoding").let { it == null || it.equals("identity", true) }) return null
        val body = response.body ?: return null
        val length = body.contentLength()
        if (length == 0L || length > 4096) return null
        val expected = when (response.code) {
            200 -> length
            206 -> {
                val match = POINTER_RANGE.matchEntire(response.header("Content-Range").orEmpty()) ?: return null
                val total = match.groupValues[2].toLongOrNull()?.takeIf { it in 1..4096 } ?: return null
                if (match.groupValues[1].toLongOrNull() != total - 1 || (length >= 0 && total != length)) return null
                total
            }
            else -> return null
        }
        val source = body.source()
        if (source.request(4097)) return null
        val bytes = source.readByteArray()
        if (expected >= 0 && bytes.size.toLong() != expected) return null
        val text = try { bytes.decodeToString(throwOnInvalidSequence = true) }
            catch (_: java.nio.charset.CharacterCodingException) { return null }
        val line = text.removePrefix("\uFEFF").trim(' ', '\t', '\r', '\n')
        if (line.any { it.isWhitespace() || it.isISOControl() || it == '\\' }) return null
        if (!line.startsWith("https://", true) && !line.startsWith("http://", true)) return null
        val url = line.toHttpUrlOrNull() ?: return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url == response.request.url || url == stream.url) return null
        return stream.pointerTarget(response.request, url)
    }

    private suspend fun inspectWindow(stream: MorePlayStream, hint: Hint): DiscInspection? {
        if (!hint.inspectBody) return hint.answer
        return readRange(stream, "bytes=${DiscDescriptors.start}-${DiscDescriptors.end}") { r ->
            val encoding = r.header("Content-Encoding")
            if (r.code != 206 || (encoding != null && !encoding.equals("identity", true)))
                return@readRange null
            val match = WINDOW_RANGE.matchEntire(r.header("Content-Range").orEmpty()) ?: return@readRange null
            val end = match.groupValues[1].toLongOrNull() ?: return@readRange null
            val total = match.groupValues[2].toLongOrNull() ?: return@readRange null
            if (end !in DiscDescriptors.start.toLong()..DiscDescriptors.end.toLong() || total <= end || end != minOf(total - 1, DiscDescriptors.end.toLong())) return@readRange null
            val length = end - DiscDescriptors.start + 1
            val body = r.body ?: return@readRange null
            if (body.contentLength() >= 0 && body.contentLength() != length) return@readRange null
            val bytes = body.source().readByteArray(length)
            if (DiscDescriptors.matches(bytes)) DiscInspection(DiscFormat.Iso)
            else DiscInspection(null, recognized = false)
        }
    }

    private suspend fun <T> readRange(stream: MorePlayStream, range: String, read: (okhttp3.Response) -> T?): T? =
        kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = morePlayClient.newCall(stream.request(range))
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = continuation.resumeWith(Result.success(null))
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    if (response.code == 412) {
                        response.close()
                        continuation.resumeWith(Result.failure(app.zmby.emby.EmbyException(MorePlayStream.REFUSED, 412)))
                        return
                    }
                    val result = try { response.use(read) } catch (_: java.io.IOException) { null }
                    continuation.resumeWith(Result.success(result))
                }
            })
        }

    /** The final response URL never leaves the live call. Keep only the inferred format. */
    internal suspend fun inspectDisc(url: String, agent: String): DiscInspection? {
        val request = Request.Builder().url(url).header("Range", "bytes=0-0").header("User-Agent", agent).build()
        return kotlinx.coroutines.suspendCancellableCoroutine { continuation ->
            val call = discClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = continuation.resumeWith(Result.success(null))
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val result = response.use {
                        if (!it.isSuccessful) return@use null
                        val path = it.request.url.pathSegments.lastOrNull().orEmpty()
                        val format = discPathFormat(it.request.url.encodedPath)
                        DiscInspection(format, format != null || path.substringAfterLast('.', "").lowercase() in VIDEO_EXTENSIONS)
                    }
                    continuation.resumeWith(Result.success(result))
                }
            })
        }
    }

    suspend fun probe(url: String, userAgent: String = this.userAgent, observe: (okhttp3.Response) -> Unit = {}): ProbeResult? = withContext(Dispatchers.IO) {
        val started = System.nanoTime()
        runCatching {
            val request = Request.Builder().url(url).header("Range", "bytes=0-0").header("User-Agent", userAgent).get().build()
            http.newCall(request).execute().use { r ->
                observe(r)
                ProbeResult(r.code, r.header("Location")?.let { r.request.url.resolve(it)?.toString() ?: it }, maxAge(r.header("Cache-Control")),
                    !r.cacheControl.noStore && !r.cacheControl.noCache, (System.nanoTime() - started) / 1_000_000)
            }
        }.onSuccess {
            ZLog.d(TAG, "probe status=${it.status} redirect=${it.isRedirect} max-age=${it.maxAgeSeconds} ${(System.nanoTime() - started) / 1_000_000}ms")
        }.onFailure {
            ZLog.w(TAG, "stream probe failed: ${it.javaClass.simpleName}")
        }.getOrNull()
    }

    /** A failed probe must not mark this line as a working Range source for a week. */
    suspend fun check(url: String, userAgent: String = this.userAgent, morePlay: Boolean = false, observe: (okhttp3.Response) -> Unit = {}): StreamCheck? {
        val current = StreamUrls.prefixOf(url)
        val first = probe(url, userAgent, observe) ?: return null
        if (first.status == 429) throw app.zmby.emby.EmbyException("视频取流限频，请稍后重试", 429)
        if (morePlay && first.status == 412) throw app.zmby.emby.EmbyException(MorePlayStream.REFUSED, 412)
        if (first.isRedirect || first.honorsRange) return StreamCheck(current, first.takeIf { it.isRedirect }, first.elapsedMs.takeIf { first.honorsRange })
        // 200 (Range ignored) or an error under this prefix: try the other one.
        val other = StreamUrls.otherPrefix(current)
        val second = probe(StreamUrls.withPrefix(url, other), userAgent, observe)
        if (second?.status == 429) throw app.zmby.emby.EmbyException("视频取流限频，请稍后重试", 429)
        if (morePlay && second?.status == 412) throw app.zmby.emby.EmbyException(MorePlayStream.REFUSED, 412)
        return when {
            second != null && (second.honorsRange || second.isRedirect) -> StreamCheck(other, second.takeIf { it.isRedirect }, second.elapsedMs.takeIf { second.honorsRange })
            first.status in 200..299 -> StreamCheck(current, null)
            second != null && second.status in 200..299 -> StreamCheck(other, null)
            else -> null
        }
    }

    companion object {
        private val POINTER_RANGE = Regex("""bytes 0-([0-9]+)/([0-9]+)""", RegexOption.IGNORE_CASE)
        private val WINDOW_RANGE = Regex("""bytes 32768-([0-9]+)/([0-9]+)""", RegexOption.IGNORE_CASE)
        private val GATEWAY = Regex("""/videos/[^/]+/stream(?:\.mp4)?/?$""", RegexOption.IGNORE_CASE)
        internal fun isGateway(path: String) = GATEWAY.containsMatchIn(path.substringBefore('?').substringBefore('#'))
        internal val VIDEO_EXTENSIONS = setOf("mkv", "mp4", "avi", "mov", "ts", "m2ts", "webm", "wmv", "mpg", "mpeg")
        private const val TAG = "Probe"

        fun maxAge(cacheControl: String?): Long? =
            cacheControl?.let { Regex("max-age\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1)?.toLongOrNull() }
    }
}
