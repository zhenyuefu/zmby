package app.zmby.playback

import app.zmby.data.MemoryCapsStore
import app.zmby.data.StreamBuffer
import app.zmby.data.StreamDelivery
import okhttp3.HttpUrl.Companion.toHttpUrl
import app.zmby.data.StreamProfile
import app.zmby.emby.*
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger

class PlaybackNetworkTest {
    private val server = MockWebServer()
    private val clock = AtomicLong(500_000)
    private val http = OkHttpClient()
    private val client = EmbyClient(http, ClientInfo(device = "test", deviceId = "d", version = "1"), clock::get)
    private val relay = StreamRelay(http, "test", clock::get, buffer = { StreamBuffer.Small })
    private val login get() = ServerSession(server.url("/").toString(), "u", "token", id = "one")

    @Before fun start() { server.start() }
    @After fun stop() { relay.stop(); server.shutdown() }

    private fun url(profile: StreamProfile, key: String = "one") =
        relay.register(server.url("/video").toString(), "video.mkv", "test", false, null, RelayPolicy(key, profile))

    private fun get(url: String, range: String = "bytes=0-") = http.newCall(
        Request.Builder().url(url).header("Range", range).build()).execute()

    @Test fun autoChoosesFromVideoAndLineEvidence() {
        fun route(redirect: Boolean?, latency: Long?, bitrate: Long? = null, container: String = "mkv") =
            PlaybackPreparer.chooseProfile(app.zmby.data.ServerCaps(redirects = redirect),
                MediaSourceInfo("v", container = container, bitrate = bitrate), null, latency)
        assertEquals(StreamProfile.Standard, route(false, 5, 100_000_000))
        assertEquals(StreamProfile.Strm, route(false, 10, container = "strm"))
        assertEquals(StreamProfile.Auto, route(true, 300, 90_000_000))
        assertEquals(StreamProfile.Overseas, route(false, 250))
        assertEquals(StreamProfile.HighBitrate, route(false, 250, 90_000_000))
        assertEquals(StreamProfile.Standard, route(null, 250))
        val slowStream = app.zmby.data.ServerCaps(redirects = false, streamLatencyMs = 550)
        assertEquals(StreamProfile.Overseas, PlaybackPreparer.chooseProfile(slowStream, MediaSourceInfo("v"), null, 20))
    }

    @Test fun autoSharesTheFirstRedirectWithTheRelayAndRechecksChangedLines() = runBlocking {
        val caps = MemoryCapsStore()
        var current = "a"
        val prep = PlaybackPreparer(client, StreamProbe(http, "test"), caps, relay, now = clock::get,
            line = { current to 15L })
        fun info() = MockResponse().setBody("""{"MediaSources":[{"Id":"v","Container":"mkv","DirectStreamUrl":"/video"}]}""")
        server.enqueue(info())
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/signed/1").setHeader("Cache-Control", "max-age=60"))
        server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 5-7/20").setBody("abc"))
        val result = prep.prepare(login, BaseItemDto("film"), 0, "v")
        assertTrue(result.launch.uri.contains("/r/"))
        get(result.launch.uri, "bytes=5-7").use { assertEquals("abc", it.body!!.string()) }
        result.releaseRelay()
        assertEquals(3, server.requestCount)
        server.takeRequest()
        assertEquals("bytes=0-0", server.takeRequest().getHeader("Range"))
        assertEquals("/signed/1", server.takeRequest().path)
        current = "b"
        server.enqueue(info())
        server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
        val direct = prep.prepare(login, BaseItemDto("film"), 0, "v")
        assertNotNull(direct.retryWithRelay)
        assertEquals(5, server.requestCount)
        assertEquals(false, caps.get("one").redirects)
    }

    @Test fun failedProbeDoesNotResurrectStaleRedirectsOrInferParallelSupport() = runBlocking {
        val caps = MemoryCapsStore()
        val prep = PlaybackPreparer(client, StreamProbe(http, "test"), caps, relay, now = clock::get,
            line = { "line" to 300L })
        caps.update("one") { it.copy(rangePrefix = "/emby", redirects = true, streamLine = "line",
            streamCheckedAt = clock.get() - app.zmby.data.ServerCaps.RECHECK_MS - 1) }
        for (status in listOf(503, 200)) {
            server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v","Container":"mkv","DirectStreamUrl":"/video"}]}"""))
            repeat(2) { server.enqueue(MockResponse().setResponseCode(status)) }
            val result = prep.prepare(login, BaseItemDto("film"), 0, "v")
            assertNotNull(result.retryWithRelay)
            assertTrue(result.launch.uri.startsWith(server.url("/video").toString()))
        }
        assertEquals(6, server.requestCount)
        assertNull(caps.get("one").redirects)
    }

    @Test fun noStoreRedirectMustBeResolvedByTheRealVideoGet() = runBlocking {
        val prep = PlaybackPreparer(client, StreamProbe(http, "test"), MemoryCapsStore(), relay)
        server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v","Container":"mkv","DirectStreamUrl":"/video"}]}"""))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/expired").setHeader("Cache-Control", "no-store"))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/fresh"))
        server.enqueue(MockResponse().setResponseCode(206).setBody("abc"))
        val prepared = prep.prepare(login, BaseItemDto("film"), 0, "v")
        get(prepared.launch.uri).use { assertEquals("abc", it.body!!.string()) }
        prepared.releaseRelay()
        assertEquals(4, server.requestCount)
        repeat(3) { server.takeRequest() }
        assertEquals("/fresh", server.takeRequest().path)
    }

    @Test fun autoNeverTriesAnotherPrefixAfterAVideo429() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v","Container":"mkv","DirectStreamUrl":"/video"}]}"""))
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "8"))
        val prep = PlaybackPreparer(client, StreamProbe(http, "test"), MemoryCapsStore(), relay)
        val failure = runCatching { prep.prepare(login, BaseItemDto("film"), 0, "v") }.exceptionOrNull()
        assertEquals(429, (failure as EmbyException).code)
        assertEquals(8, relay.videoLimit("one").seconds())
        server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v","Container":"mkv","DirectStreamUrl":"/video"}]}"""))
        val again = runCatching { prep.prepare(login, BaseItemDto("film"), 0, "v") }.exceptionOrNull()
        assertEquals(429, (again as EmbyException).code)
        assertEquals(3, server.requestCount)
    }

    @Test fun fastProfilesSkipOptionalProbesButUseFreshPlaybackSessions() = runBlocking {
        val caps = MemoryCapsStore()
        val prep = PlaybackPreparer(client, StreamProbe(http, "test"), caps, relay)
        val source = MediaSourceInfo("v", path = "film.strm")
        for (profile in StreamProfile.entries.filter { it != StreamProfile.Auto && it != StreamProfile.Standard }) {
            caps.update("one") { it.copy(streamProfile = profile) }
            server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v","Path":"film.strm","DirectStreamUrl":"/play?sig=fresh"}]}"""))
            prep.inspectSelectedDisc(login, "film", source)
            val result = prep.prepare(login, BaseItemDto("film"), 0, "v")
            assertEquals("true", server.takeRequest().requestUrl!!.queryParameter("IsPlayback"))
            assertEquals(profile.preferRelay, result.launch.uri.contains("/r/"))
            assertEquals(!profile.preferRelay, result.retryWithRelay != null)
            result.releaseRelay()
        }
        assertEquals(4, server.requestCount)
    }

    @Test fun cloudUsesRealFirstRangeAndRenewsSignedTarget() {
        val local = url(StreamProfile.Cloud)
        fun redirect(id: Int) = MockResponse().setResponseCode(302).setHeader("Location", "/signed/$id")
        fun body() = MockResponse().setResponseCode(206).setBody("abc").setHeader("Content-Range", "bytes 5-7/20")
        server.enqueue(redirect(1))
        server.enqueue(body())
        server.enqueue(MockResponse().setResponseCode(403))
        server.enqueue(redirect(2))
        server.enqueue(body())
        repeat(2) { get(local, "bytes=5-7").use { assertEquals("abc", it.body!!.string()) } }
        assertEquals(5, server.requestCount)
        for (path in listOf("/video", "/signed/1", "/signed/1", "/video", "/signed/2")) {
            val r = server.takeRequest()
            assertEquals(path, r.path)
            assertEquals("bytes=5-7", r.getHeader("Range"))
        }
    }

    @Test fun cloudSerializesPlayerConnectionsAcrossSessions() {
        val a = url(StreamProfile.Cloud)
        val b = url(StreamProfile.Cloud)
        server.enqueue(MockResponse().setBody("x").setBodyDelay(450, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("y"))
        get(a).use { first ->
            server.takeRequest()
            val second = java.util.concurrent.CompletableFuture.supplyAsync { get(b).use { it.body!!.string() } }
            assertNull(server.takeRequest(100, TimeUnit.MILLISECONDS))
            assertEquals("x", first.body!!.string())
            assertEquals("y", second.get(3, TimeUnit.SECONDS))
        }
    }

    @Test fun abandonedSeekIsDroppedBeforeContactingVideoServer() {
        val local = url(StreamProfile.Cloud)
        val uri = java.net.URI(local)
        server.enqueue(MockResponse().setBody("x").setBodyDelay(450, TimeUnit.MILLISECONDS))
        server.enqueue(MockResponse().setBody("y"))
        get(local).use { first ->
            server.takeRequest()
            java.net.Socket(uri.host, uri.port).use { socket ->
                val request = "GET ${uri.rawPath} HTTP/1.1\r\nHost: localhost\r\nRange: bytes=500000-\r\n\r\n"
                socket.getOutputStream().write(request.toByteArray())
            }
            assertEquals("x", first.body!!.string())
        }
        get(local, "bytes=900000-").use { assertEquals("y", it.body!!.string()) }
        assertEquals("bytes=900000-", server.takeRequest().getHeader("Range"))
        assertEquals(2, server.requestCount)
    }

    @Test fun retryAfterCoolsOnlyOneServerEvenAcrossSessions() {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5"))
        repeat(2) {
            get(url(StreamProfile.Cloud)).use { assertEquals(429, it.code); assertEquals("5", it.header("Retry-After")) }
        }
        assertEquals(1, server.requestCount)
        server.enqueue(MockResponse().setBody("another"))
        get(url(StreamProfile.Cloud, "two")).use { assertEquals("another", it.body!!.string()) }
        clock.addAndGet(5001)
        server.enqueue(MockResponse().setBody("ok"))
        get(url(StreamProfile.Cloud)).use { assertEquals("ok", it.body!!.string()) }
    }

    @Test fun videoCooldownDoesNotBlockEmbyOrArtwork() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "60"))
        val local = url(StreamProfile.Cloud)
        get(local).use { assertEquals(429, it.code) }
        server.enqueue(MockResponse().setBody("""{"Id":"i"}"""))
        assertEquals("i", client.item(login, "i").id)
        server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v"}]}"""))
        assertEquals("v", client.playbackInfo(login, "i", 0).mediaSources.single().id)
        server.enqueue(MockResponse().setBody("image"))
        get(server.url("/poster").toString()).use { assertEquals("image", it.body!!.string()) }
        get(local).use { assertEquals(429, it.code) }
        assertEquals(4, server.requestCount)
    }

    private fun serveRanges(bytes: ByteArray, modify: (RecordedRequest, MockResponse) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val (first, end) = StreamRelay.parseRange(request.getHeader("Range"))!!
                val last = end ?: bytes.lastIndex.toLong()
                val response = MockResponse().setResponseCode(206)
                    .setHeader("Content-Range", "bytes $first-$last/${bytes.size}").setHeader("ETag", "\"file\"")
                    .setBody(Buffer().write(bytes, first.toInt(), (last - first + 1).toInt()))
                return modify(request, response)
            }
        }
    }

    @Test fun sameSiteRequiresAnActualSiteAndNeverDowngradesHttps() {
        fun matches(a: String, b: String) = VideoDelivery.sameSite(a.toHttpUrl(), b.toHttpUrl())
        assertTrue(matches("https://media.example.org", "https://edge.example.org/v?sig=x"))
        assertTrue(matches("http://nas:8096", "https://nas"))
        assertFalse(matches("https://media.example.org", "http://media.example.org"))
        assertFalse(matches("https://media.example.org", "https://media.example.org.example.com"))
        assertFalse(matches("https://a.github.io", "https://b.github.io"))
        assertFalse(matches("http://127.0.0.1", "http://127.0.0.2"))
        assertFalse(matches("http://nas", "http://box"))
    }

    @Test fun redirectClassificationUsesTheWholeChainAndTheFinalValidator() {
        fun step(url: String, previous: Response? = null) = Response.Builder()
            .request(Request.Builder().url(url).build()).code(302).protocol(okhttp3.Protocol.HTTP_1_1)
            .message("redirect").header("CF-Ray", "mock").priorResponse(previous).build()
        val origin = "https://media.example.org".toHttpUrl()
        val edge = "https://edge.example.org/video?sign=x"
        val external = step("https://storage.example.net/file")
        val local = step(edge, step(origin.toString()))
        assertEquals(StreamDelivery.Adaptive, VideoDelivery.classify(origin, local, true))
        assertEquals(StreamDelivery.Single, VideoDelivery.classify(origin, local, false))
        assertEquals(StreamDelivery.External, VideoDelivery.classify(origin, external, true))
        assertEquals(StreamDelivery.External, VideoDelivery.classify(origin, step(edge, external), true))
    }

    @Test fun autoSplitsSameSiteVideoWithoutReplayingNoStoreRedirectForEverySlice() {
        val data = ByteArray(9 * 1024 * 1024 + 77) { (it % 211).toByte() }
        val entries = AtomicInteger()
        val slices = AtomicInteger()
        serveRanges(data) { request, response ->
            if (request.requestUrl!!.encodedPath == "/video") {
                entries.incrementAndGet()
                MockResponse().setResponseCode(302).setHeader("Location", "/edge?sig=test").setHeader("Cache-Control", "no-store")
            } else {
                if (request.getHeader("If-Range") != null) slices.incrementAndGet()
                response
            }
        }
        val local = url(StreamProfile.Auto)
        get(local).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertTrue(slices.get() >= 2)
        assertEquals(1, entries.get())
        get(local, "bytes=33-37").use { assertArrayEquals(data.copyOfRange(33, 38), it.body!!.bytes()) }
        assertEquals(2, entries.get())
    }

    @Test fun smallestAutomaticWindowNeverReadsPastTheRequestedEnd() {
        val data = ByteArray(2 * 1024 * 1024) { (it % 223).toByte() }
        serveRanges(data) { _, response -> response }
        get(url(StreamProfile.Auto), "bytes=33-1572896").use {
            assertArrayEquals(data.copyOfRange(33, 1572897), it.body!!.bytes())
        }
        assertEquals(2, server.requestCount)
    }

    @Test fun autoExternalRedirectKeepsASingleReadEvenWithCloudflareHeadersAndStrongValidator() {
        val data = ByteArray(3 * 1024 * 1024) { (it % 199).toByte() }
        serveRanges(data) { request, response ->
            if (request.requestUrl!!.encodedPath == "/video")
                MockResponse().setResponseCode(302).setHeader("Location", server.url("/storage").newBuilder().host("127.0.0.1").build())
            else response.setHeader("CF-Ray", "mock")
        }
        get(url(StreamProfile.Auto)).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertEquals(2, server.requestCount)
    }

    @Test fun adaptiveReadsUseTransferRateReadyBytesAndBackpressureWithHysteresis() {
        val demand = RangeDemand(50_000_000, 3)
        fun read(fetch: Long, wait: Long, write: Long, ready: Long) =
            demand.sample(1_000_000, fetch * 1_000_000, wait * 1_000_000, write * 1_000_000, ready)
        assertEquals(2, read(1000, 0, 1, 0))
        assertEquals(8_000_000, demand.bitsPerSecond)
        assertEquals(3, read(1000, 0, 1, 0))
        repeat(6) { read(50, 0, 100, 2_000_000) }
        assertEquals(1, demand.parallelism)
        // A greedy startup read alone must not increase concurrency when one worker is ample.
        repeat(4) { read(50, 40, 1, 0) }
        assertEquals(1, demand.parallelism)
        repeat(3) { read(250, 80, 1, 0) }
        assertEquals(2, demand.parallelism)
        repeat(3) { read(50, 0, 1, 2_000_000) }
        assertEquals(1, demand.parallelism)
        repeat(10) { read(500, 90, 1, 0) }
        assertEquals(3, demand.parallelism)
    }

    @Test fun limitedServerRestartsWithOneConnectionAndLaterRecovers() {
        val data = ByteArray(4 * 1024 * 1024) { (it % 251).toByte() }
        val slices = AtomicInteger()
        serveRanges(data) { req, response ->
            if (req.getHeader("If-Range") != null && slices.incrementAndGet() == 1)
                MockResponse().setResponseCode(429).setHeader("Retry-After", "2") else response
        }
        val local = url(StreamProfile.Auto)
        get(local).use { assertArrayEquals(data, it.body!!.bytes()) }
        get(url(StreamProfile.Auto)).use { assertEquals(429, it.code) }
        clock.addAndGet(2001)
        get(local).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertEquals(1, slices.get())
        clock.addAndGet(120_000)
        get(local).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertTrue(slices.get() > 1)
    }

    @Test fun concurrentSlicesArriveOutOfOrderButAreDeliveredInOrder() {
        val data = ByteArray(6 * 1024 * 1024 + 123) { (it % 251).toByte() }
        val overlap = CountDownLatch(2)
        val count = AtomicInteger()
        serveRanges(data) { request, response ->
            if (request.getHeader("If-Range") == "\"file\"" && count.incrementAndGet() in 2..3) {
                overlap.countDown()
                if (!overlap.await(3, TimeUnit.SECONDS)) return@serveRanges MockResponse().setResponseCode(500)
                if (request.getHeader("Range")!!.startsWith("bytes=2097169-")) response.setBodyDelay(80, TimeUnit.MILLISECONDS)
            }
            response
        }
        get(url(StreamProfile.HighBitrate), "bytes=17-").use {
            assertEquals(206, it.code)
            assertArrayEquals(data.copyOfRange(17, data.size), it.body!!.bytes())
        }
        assertEquals(0L, overlap.count)
        assertEquals(6, count.get())
    }

    @Test fun lowBitrateUsesAShortFirstSliceAndKeepsReadingIfItStalls() {
        val data = ByteArray(4 * 1024 * 1024 + 33) { (it % 223).toByte() }
        val requested = java.util.concurrent.atomic.AtomicReference<String>()
        serveRanges(data) { request, response ->
            if (request.getHeader("If-Range") == null) response else {
                requested.set(request.getHeader("Range"))
                response.setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
        }
        val local = relay.register(server.url("/video").toString(), "video.mkv", "test", false, null,
            RelayPolicy("one", StreamProfile.Overseas, 3_000_000))
        http.newBuilder().readTimeout(4, TimeUnit.SECONDS).build().newCall(
            Request.Builder().url(local).header("Range", "bytes=13-").build()).execute().use {
            assertArrayEquals(data.copyOfRange(13, data.size), it.body!!.bytes())
        }
        assertEquals("bytes=1048589-1572876", requested.get())
        assertEquals(2, server.requestCount)
    }

    @Test fun rejectedSpeculationKeepsOriginalStreamAndSuppressesFurtherRequests() {
        val data = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        serveRanges(data) { request, response ->
            if (request.getHeader("If-Range") == null) response
            else MockResponse().setResponseCode(429).setHeader("Retry-After", "60")
        }
        val local = url(StreamProfile.Overseas)
        get(local).use { assertArrayEquals(data, it.body!!.bytes()) }
        get(local).use { assertEquals(429, it.code) }
        assertEquals(2, server.requestCount)
    }

    @Test fun changedEntityIsNeverSplicedAndWeakValidatorIsNeverPrefetched() {
        val data = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        serveRanges(data) { request, response ->
            if (request.getHeader("If-Range") == null) response
            else response.setHeader("ETag", "\"other\"").setBody(Buffer().write(ByteArray(1024 * 1024)))
        }
        val local = url(StreamProfile.Overseas)
        repeat(2) { get(local).use { assertArrayEquals(data, it.body!!.bytes()) } }
        assertEquals(3, server.requestCount)
        serveRanges(data) { _, response -> response.setHeader("ETag", "W/\"file\"") }
        get(url(StreamProfile.Overseas)).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertEquals(4, server.requestCount)
    }

    @Test fun adaptiveBufferIsBoundedAndCloudNeverSplitsLargeReads() {
        assertEquals(1024 * 1024, bufferedBytes(500_000, StreamBuffer.Normal))
        assertEquals(4 * 1024 * 1024, bufferedBytes(100_000_000, StreamBuffer.Small))
        assertEquals(10_000_000, bufferedBytes(80_000_000, StreamBuffer.Large))
        val data = ByteArray(5 * 1024 * 1024 + 75) { (it % 227).toByte() }
        serveRanges(data) { _, response -> response }
        get(url(StreamProfile.Cloud)).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertEquals(1, server.requestCount)
    }

    @Test fun shortReadAfterSwitchResumesAtTheFirstMissingByte() {
        val data = ByteArray(6 * 1024 * 1024 + 75) { (it % 223).toByte() }
        val resumed = AtomicLong()
        serveRanges(data) { request, response ->
            val first = StreamRelay.parseRange(request.getHeader("Range"))!!.first
            if (first != 0L && request.getHeader("If-Range") == null) resumed.set(first)
            if (first == 2097152L && request.getHeader("If-Range") != null)
                response.setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            else response
        }
        get(url(StreamProfile.Overseas)).use { assertArrayEquals(data, it.body!!.bytes()) }
        assertEquals(2097152L, resumed.get())
    }

    @Test fun subtitleWarmupSharesWorkAndHonorsNoStoreAndIdentity() = runBlocking {
        var ua = "test"
        val downloader = SubtitleDownloader(http) { ua }
        val link = server.url("/sub").toString()
        server.enqueue(MockResponse().setBody("hello"))
        val first = async { downloader.download(link) }
        val other = async { downloader.download(link) }
        assertArrayEquals(first.await(), other.await())
        assertEquals(1, server.requestCount)
        ua = "other"
        repeat(2) {
            server.enqueue(MockResponse().setBody("new").setHeader("Cache-Control", "no-store"))
            assertEquals("new", downloader.download(link).decodeToString())
        }
        assertEquals(3, server.requestCount)
    }
}
