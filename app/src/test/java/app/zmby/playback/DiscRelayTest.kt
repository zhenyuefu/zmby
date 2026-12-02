package app.zmby.playback

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class DiscRelayTest {
    private val size = 25_821_184
    private val tailStart = size - 1024 * 1024
    private val clock = AtomicLong(1000)
    private val http = OkHttpClient()
    private val origin = MockWebServer()
    private val relay = StreamRelay(http, "fixture", clock::get)
    private val requests = CopyOnWriteArrayList<String?>()
    private val pattern = ByteArray(65536) { (it * 31 / 7).toByte() }
    @Volatile private var refuse = false
    @Volatile private var badWindow = false
    @Volatile private var cacheControl = "max-age=30"

    init {
        origin.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                requests += range
                if (refuse) return MockResponse().setResponseCode(412)
                if (badWindow && range == "bytes=$tailStart-${size - 1}")
                    return MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-2/$size").setBody("bad")
                val parsed = StreamRelay.parseRange(range)
                val first = parsed?.first?.toInt() ?: 0
                val last = parsed?.second?.toInt() ?: (size - 1)
                val response = MockResponse().setHeader("Accept-Ranges", "bytes").setHeader("Cache-Control", cacheControl)
                if (range != null) response.setResponseCode(206).setHeader("Content-Range", "bytes $first-$last/$size")
                if (request.method == "HEAD") return response.setHeader("Content-Length", last - first + 1)
                val body = Buffer()
                var pos = first
                while (pos <= last) {
                    val offset = pos % pattern.size
                    val count = minOf(pattern.size - offset, last - pos + 1)
                    body.write(pattern, offset, count)
                    pos += count
                }
                return response.setBody(body)
            }
        }
    }

    private fun local(cache: Boolean): String {
        val url = origin.url("/disc.iso").toString()
        return relay.register(MorePlayStream.create(url, url, null, "fixture"), "disc.iso", cacheDisc = cache, refresh = null)
    }

    private fun request(url: String, range: String? = null, head: Boolean = false) = http.newCall(Request.Builder().url(url)
        .apply { if (head) head(); if (range != null) header("Range", range) }.build()).execute()

    @After fun close() {
        relay.stop()
        origin.shutdown()
    }

    @Test fun recordedZidooReadsReachOriginFiveTimesAndKeepEveryOffset() {
        val offsets = listOf(null, 25_032_704, 24_983_552, 1_081_344, 733_184, 14_206_976)
        for (cache in listOf(false, true)) {
            val url = local(cache)
            requests.clear()
            for (offset in offsets) {
                val start = offset ?: 0
                request(url, offset?.let { "bytes=$it-" }).use { r ->
                    assertEquals(if (offset == null) 200 else 206, r.code)
                    assertEquals((size - start).toString(), r.header("Content-Length"))
                    if (offset != null) assertEquals("bytes $offset-${size - 1}/$size", r.header("Content-Range"))
                    val count = if (start >= tailStart) size - start else 512
                    assertArrayEquals(ByteArray(count) { pattern[(start + it) % pattern.size] },
                        r.body!!.source().readByteArray(count.toLong()))
                }
            }
            val expected = if (cache) listOf(null, "bytes=$tailStart-${size - 1}", "bytes=1081344-", "bytes=733184-", "bytes=14206976-")
                else offsets.map { offset -> offset?.let { "bytes=$it-" } }
            assertEquals(expected, requests.toList())
            repeat(2) { request(url, head = true).use { assertEquals(size.toString(), it.header("Content-Length")) } }
            assertEquals(if (cache) 5 else 8, requests.size)
            relay.unregister(url)
        }
    }

    @Test fun concurrentTailReadsShareOneFillAndARefusalStopsEvenCachedReads() {
        val url = local(true)
        request(url, head = true).close()
        val pool = Executors.newFixedThreadPool(2)
        try {
            val reads = listOf(25_032_704, 24_983_552).map { first ->
                pool.submit<Boolean> { request(url, "bytes=$first-").use { it.body!!.bytes().size == size - first } }
            }
            assertTrue(reads.all { it.get() })
        } finally { pool.shutdownNow() }
        request(url, "bytes=-20").use { assertArrayEquals(ByteArray(20) { pattern[(size - 20 + it) % pattern.size] }, it.body!!.bytes()) }
        assertEquals(2, requests.size)
        refuse = true
        request(url, "bytes=4-7").use { assertEquals(412, it.code) }
        request(url, "bytes=-20").use { assertEquals(412, it.code) }
        request(url, head = true).use { assertEquals(412, it.code) }
        assertEquals(3, requests.size)
    }

    @Test fun malformedTailIsDiscardedAndExpiryAndNoStoreRequireUpstream() {
        val url = local(true)
        cacheControl = "max-age=2"
        request(url, head = true).close()
        badWindow = true
        val first = 25_032_704
        request(url, "bytes=$first-").use {
            assertArrayEquals(ByteArray(size - first) { n -> pattern[(first + n) % pattern.size] }, it.body!!.bytes())
        }
        assertEquals(listOf(null, "bytes=$tailStart-${size - 1}", "bytes=$first-"), requests.toList())
        clock.addAndGet(2001)
        cacheControl = "no-store"
        repeat(2) { request(url, head = true).use { assertEquals(200, it.code) } }
        assertEquals(5, requests.size)
    }
}
