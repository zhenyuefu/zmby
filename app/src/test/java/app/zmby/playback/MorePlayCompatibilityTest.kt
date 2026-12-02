package app.zmby.playback

import app.zmby.data.Override as RelayOverride
import app.zmby.data.MemoryCapsStore
import app.zmby.data.isMorePlay
import app.zmby.data.recordProduct
import app.zmby.emby.*
import app.zmby.media.DiscFormat
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class MorePlayCompatibilityTest {
    private val http = OkHttpClient()
    private val client = EmbyClient(http, ClientInfo(device = "test", deviceId = "d", version = "1"))
    private val caps = MemoryCapsStore()
    private val brand = SystemInfoPublic("instance", "家庭影院", "4.8.0.0", " MorePlay Emby Compatible ")
    private fun session(s: MockWebServer) = ServerSession(s.url("/").toString(), "user", "token", serverId = "instance", id = "registered")
    private fun headers(vararg pairs: Pair<String, String>) = PlaybackHeaders(buildJsonObject { pairs.forEach { put(it.first, it.second) } })
    private fun udf() = ByteArray(32768).also { bytes ->
        listOf("BEA01", "NSR03", "TEA01").forEachIndexed { i, id ->
            id.toByteArray().copyInto(bytes, 2048 * i + 1)
            bytes[2048 * i + 6] = 1
        }
    }

    @Test fun loginAndMeasurementConsumeExistingIdentityResponses() = runBlocking {
        MockWebServer().use { s ->
            val info = """{"ServerName":"家庭影院","Id":"instance","ProductName":" MorePlay Emby Compatible "}"""
            s.enqueue(MockResponse().setBody("""{"User":{"Id":"user"},"AccessToken":"test","ServerId":"instance"}"""))
            s.enqueue(MockResponse().setBody(info))
            val session = client.authenticate(s.url("/").toString(), "user", "password").copy(id = "registered")
            caps.recordProduct(session.id, session.baseUrl, session.loginInfo!!)
            assertTrue(caps.isMorePlay(session))
            assertEquals(2, s.requestCount)
            assertFalse(caps.isMorePlay(session.copy(baseUrl = session.baseUrl + "/other")))
            assertFalse(caps.isMorePlay(session.copy(serverId = "different")))
            assertFalse(caps.isMorePlay(session.copy(id = "another")))
            s.enqueue(MockResponse().setBody("""{"ServerName":"MorePlay","Id":"instance"}"""))
            client.ping(session.baseUrl) { caps.recordProduct(session.id, session.baseUrl, it) }
            assertEquals(3, s.requestCount)
            assertFalse(caps.isMorePlay(session))
        }
    }

    @Test fun onlyConfirmedMorePlayReadsTheWindowAndRelaysHeaders() = runBlocking {
        for (confirmed in listOf(false, true)) MockWebServer().use { s ->
            val received = CopyOnWriteArrayList<RecordedRequest>()
            val gateway = "/emby/Videos/film/stream.mp4"
            val info = """{"MediaSources":[{"Id":"v","Path":"$gateway","DirectStreamUrl":"$gateway","AddApiKeyToDirectStreamUrl":false,"RequiredHttpHeaders":{"Referer":"https://source.example/","User-Agent":"Fixture"}}]}"""
            s.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    received += request
                    if (request.method == "POST") return MockResponse().setBody(info)
                    if (confirmed && (request.getHeader("Referer") == null || request.getHeader("User-Agent") != "Fixture"))
                        return MockResponse().setResponseCode(403)
                    return when (request.getHeader("Range")) {
                        "bytes=32768-65535" -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 32768-65535/999999")
                            .setBody(Buffer().write(udf()))
                        "bytes=100-103" -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 100-103/999999").setBody("disc")
                        else -> MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-0/999999").setBody("x")
                    }
                }
            }
            val session = session(s)
            caps.update(session.id) { it.copy(rangePrefix = "", streamCheckedAt = System.currentTimeMillis()) }
            caps.recordProduct(session.id, session.baseUrl, if (confirmed) brand else brand.copy(productName = "Emby"))
            val relay = StreamRelay(http, "test")
            try {
                val preparer = PlaybackPreparer(client, StreamProbe(http, "test"), caps, relay)
                val source = MediaSourceInfo(id = "v", path = gateway)
                preparer.inspectSelectedDisc(session, "film", source)
                val result = preparer.prepare(session, BaseItemDto(id = "film", mediaSources = listOf(source)), 0, "v", bluRayMenu = true)
                assertEquals(if (confirmed) 4 else 3, received.size)
                assertEquals(if (confirmed) DiscFormat.Iso else null, result.disc)
                assertEquals(confirmed, result.relaysRequiredHeaders)
                if (confirmed) {
                    assertTrue(result.launch.uri.endsWith("/disc.iso"))
                    http.newCall(Request.Builder().url(result.launch.uri).header("Range", "bytes=100-103").build()).execute().use {
                        assertEquals(206, it.code)
                        assertEquals("disc", it.body!!.string())
                    }
                    assertTrue(received.filter { it.method == "GET" }.all { it.requestUrl!!.query == null })
                } else {
                    assertTrue(result.launch.uri.contains("api_key=token"))
                    assertEquals(null, received.first { it.method == "GET" }.getHeader("Referer"))
                }
                result.releaseRelay()
            } finally { relay.stop() }
        }
    }

    @Test fun autoRelaysConfirmedMorePlaySpiderQuarkIsoWithANativeSuffix() = runBlocking {
        MockWebServer().use { server ->
            val path = "/spider/test/proxy/quark/movie.ISO"
            val session = session(server)
            val relay = StreamRelay(http, "test")
            try {
                for ((confirmed, setting) in listOf(true to RelayOverride.Auto, true to RelayOverride.Off,
                    false to RelayOverride.Auto)) {
                    caps.recordProduct(session.id, session.baseUrl, if (confirmed) brand else brand.copy(productName = "Emby"))
                    caps.update(session.id) { it.copy(relay = setting, rangePrefix = "", streamCheckedAt = System.currentTimeMillis()) }
                    server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"v","Path":"$path","DirectStreamUrl":"$path","AddApiKeyToDirectStreamUrl":false}]}"""))
                    val prepared = PlaybackPreparer(client, StreamProbe(http, "test"), caps, relay)
                        .prepare(session, BaseItemDto(id = "film"), 0, "v")
                    val expected = confirmed && setting == RelayOverride.Auto
                    assertEquals(expected, prepared.launch.uri.endsWith("/disc.iso"))
                    assertEquals("POST", server.takeRequest().method)
                    prepared.releaseRelay()
                }
                assertEquals(3, server.requestCount)
            } finally { relay.stop() }
        }
    }

    @Test fun redirectsDropOriginBoundHeadersAndKeepTheRange() {
        MockWebServer().use { a -> MockWebServer().use { b ->
            a.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/same"))
            a.enqueue(MockResponse().setResponseCode(302).addHeader("Location", b.url("/final")))
            b.enqueue(MockResponse().setBody("ok"))
            val url = a.url("/start").toString()
            val policy = MorePlayStream.create(url, url, headers("Cookie" to "test=value", "Referer" to "https://source.example/",
                "Authorization" to "Bearer sample", "Origin" to "https://source.example", "User-Agent" to "fixture"), "test")
            MorePlayStream.client(http).newCall(policy.request("bytes=0-0")).execute().use { assertEquals(200, it.code) }
            repeat(2) { assertEquals("test=value", a.takeRequest().getHeader("Cookie")) }
            val last = b.takeRequest()
            for (name in listOf("Cookie", "Authorization", "Referer", "Origin")) assertNull(last.getHeader(name))
            assertEquals("bytes=0-0", last.getHeader("Range"))
            assertEquals("fixture", last.getHeader("User-Agent"))
        } }
    }

    @Test fun refreshReplaysOnlyTheSameEntityAndOnce() {
        for (sameEntity in listOf(false, true)) MockWebServer().use { s ->
            fun part(tag: String) = MockResponse().setResponseCode(206).setHeader("ETag", "\"$tag\"")
                .setHeader("Content-Range", "bytes 0-3/20").setBody("disc")
            s.enqueue(part("old"))
            s.enqueue(MockResponse().setResponseCode(403))
            s.enqueue(part(if (sameEntity) "old" else "new"))
            val relay = StreamRelay(http, "test")
            try {
                fun stream(path: String) = MorePlayStream.create(s.url(path).toString(), s.url("/").toString(), headers("User-Agent" to "test"), "test")
                var refreshed = 0
                val url = relay.register(stream("/old"), "disc.iso") { refreshed++; stream("/updated") }
                fun get() = http.newCall(Request.Builder().url(url).header("Range","bytes=0-3").build()).execute().use { it.code }
                assertEquals(206, get())
                assertEquals(if (sameEntity) 206 else 502, get())
                assertEquals(1, refreshed)
                assertEquals("/old", s.takeRequest().path)
                assertEquals("/old", s.takeRequest().path)
                assertEquals("/updated", s.takeRequest().path)
                relay.unregister(url)
                assertEquals(404, get())
            } finally { relay.stop() }
        }
    }

    @Test fun validatesAndNeverSerializesMediaHeaders() {
        val json = Json { ignoreUnknownKeys = true }
        val source = json.decodeFromString(MediaSourceInfo.serializer(), """{"Id":"v","RequiredHttpHeaders":{"Cookie":"sensitive-marker"}}""")
        assertFalse(source.toString().contains("sensitive-marker"))
        assertFalse(json.encodeToString(MediaSourceInfo.serializer(), source).contains("sensitive-marker"))
        val url = "https://media.example/file.iso"
        for (bad in listOf(headers("UA" to "bad"), headers("Referer" to "bad\r\nvalue"), headers("Origin" to "a", "origin" to "b"))) {
            assertThrows(EmbyException::class.java) { MorePlayStream.create(url, url, bad, "agent") }
        }
        assertThrows(EmbyException::class.java) { MorePlayStream.create("http://other.example/", url, source.requiredHttpHeaders, "agent") }
    }

    @Test fun invalidRangesAndOrdinaryBytesLeaveOpaqueStreamsUnclassified() = runBlocking {
        val window = "bytes 32768-65535/999999"
        val responses = listOf(
            MockResponse().setResponseCode(200).setBody(Buffer().write(udf())),
            MockResponse().setResponseCode(416),
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-32767/999999").setBody(Buffer().write(udf())),
            MockResponse().setResponseCode(206).setHeader("Content-Range", window).setBody("short"),
            MockResponse().setResponseCode(206).setHeader("Content-Range", window).setHeader("Content-Encoding", "gzip").setBody(Buffer().write(udf())),
            MockResponse().setResponseCode(206).setHeader("Content-Range", window).setBody(Buffer().write(ByteArray(32768))),
        )
        MockWebServer().use { server ->
            val url = server.url("/emby/Videos/v/stream.mp4").toString()
            val stream = MorePlayStream.create(url, url, null, "test")
            val probe = StreamProbe(http, "test")
            for (response in responses) {
                server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
                server.enqueue(response)
                assertNull(probe.inspectMorePlay(stream)?.format)
                assertEquals("bytes=0-4095", server.takeRequest().getHeader("Range"))
                assertEquals("bytes=32768-65535", server.takeRequest().getHeader("Range"))
            }
        }
    }

    @Test fun redirectedNamesAvoidTheDescriptorWindow() = runBlocking {
        MockWebServer().use { server ->
            val start = server.url("/emby/Videos/v/stream.mp4").toString()
            for (extension in listOf("ISO", "BluRayIso", "mp4")) {
                val signedPath = "/movie.$extension?sig=unchanged%2Bvalue"
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", signedPath))
                server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
                val answer = StreamProbe(http, "test").inspectMorePlay(MorePlayStream.create(start, start, null, "test"))
                assertEquals(if (extension == "mp4") null else DiscFormat.Iso, answer?.format)
                assertEquals("bytes=0-4095", server.takeRequest().getHeader("Range"))
                assertEquals(signedPath, server.takeRequest().path)
            }
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun preparesFreshPointerForBothNamedStrmAndOpaqueGateway() = runBlocking {
        for (named in listOf(false, true)) MockWebServer().use { server ->
            val gateway = "/emby/Videos/film/stream.mp4"
            val wrapper = if (named) "film.ISO.strm" else gateway
            val info = """{"MediaSources":[{"Id":"v","Path":"$wrapper","DirectStreamUrl":"$gateway","AddApiKeyToDirectStreamUrl":false}]}"""
            var revision = 0
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "POST") return MockResponse().setBody(info)
                    if (request.requestUrl!!.encodedPath != gateway) return MockResponse().setResponseCode(404)
                    val text = "\uFEFF " + server.url("/real.ISO?signature=rev${++revision}%2Bok") + "\r\n"
                    val bytes = text.toByteArray()
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes 0-${bytes.size - 1}/${bytes.size}").setBody(Buffer().write(bytes))
                }
            }
            val session = session(server)
            caps.recordProduct(session.id, session.baseUrl, brand)
            val preparer = PlaybackPreparer(client, StreamProbe(http, "test"), caps)
            val shown = MediaSourceInfo(id = "v", path = wrapper)
            preparer.inspectSelectedDisc(session, "film", shown)
            val result = preparer.prepare(session, BaseItemDto(id = "film", mediaSources = listOf(shown)), 0, "v")
            assertEquals(DiscFormat.Iso, result.disc)
            assertEquals(if (named) 1 else 2, revision)
            assertEquals(server.url("/real.ISO?signature=rev${revision}%2Bok").toString(), result.launch.uri)
        }
    }

    @Test fun previewAndPlayReadAnUnchangedOpaquePointerOnlyOnce() = runBlocking {
        for (change in listOf("none", "url", "header")) MockWebServer().use { server ->
            var revision = 0
            val mediaRanges = CopyOnWriteArrayList<String?>()
            val wrapper = "/emby/Videos/v/stream.mp4"
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when {
                    request.method == "POST" -> {
                        revision++
                        val ua = if (change == "header") "Source$revision" else "Source"
                        MockResponse().setBody("""{"MediaSources":[{"Id":"v","Path":"$wrapper","DirectStreamUrl":"$wrapper","AddApiKeyToDirectStreamUrl":false,"RequiredHttpHeaders":{"User-Agent":"$ua"}}]}""")
                    }
                    request.requestUrl!!.encodedPath == wrapper -> {
                        val signature = if (change == "url") revision else 1
                        MockResponse().setBody(server.url("/jump/opaque?sig=$signature").toString())
                    }
                    request.requestUrl!!.encodedPath == "/jump/opaque" -> MockResponse().setResponseCode(302)
                        .setHeader("Location", if (change != "none" && revision == 2) "/movie.mkv" else "/movie.ISO")
                    else -> {
                        mediaRanges += request.getHeader("Range")
                        MockResponse().setResponseCode(206).setBody("x")
                    }
                }
            }
            val session = session(server)
            caps.recordProduct(session.id, session.baseUrl, brand)
            val relay = StreamRelay(http, "test")
            try {
                val preparer = PlaybackPreparer(client, StreamProbe(http, "test"), caps, relay)
                val shown = MediaSourceInfo(id = "v", path = wrapper)
                preparer.inspectSelectedDisc(session, "film", shown)
                val result = preparer.prepare(session, BaseItemDto(id = "film", mediaSources = listOf(shown)), 0, "v")
                assertEquals(if (change == "none") DiscFormat.Iso else null, result.disc)
                assertEquals(if (change == "none") listOf("bytes=0-0") else List(2) { "bytes=0-0" }, mediaRanges)
                if (change == "none") {
                    // The six GETs observed on the Z9X 8K, including the actual seek.
                    val playerRanges = listOf(null, "bytes=25032704-", "bytes=24983552-", "bytes=1081344-", "bytes=733184-", "bytes=14206976-")
                    for (range in playerRanges) {
                        val request = Request.Builder().url(result.launch.uri).apply { range?.let { header("Range", it) } }.build()
                        http.newCall(request).execute().use { assertEquals("x", it.body!!.string()) }
                    }
                    assertEquals(listOf("bytes=0-0") + playerRanges, mediaRanges)
                }
                result.releaseRelay()
            } finally { relay.stop() }
        }
    }

    @Test fun upstream412StopsLaterHeadAndRangeRequestsForThatRelayOnly() {
        MockWebServer().use { server ->
            val url = server.url("/media").toString()
            val relay = StreamRelay(http, "test")
            val stream = MorePlayStream.create(url, url, headers("User-Agent" to "test"), "test")
            fun fetch(local: String, method: String) = http.newCall(Request.Builder().url(local)
                .method(method, null).header("Range", "bytes=42-60").build()).execute().use { it.code }
            try {
                for (gateway in listOf(false, true)) {
                    val before = server.requestCount
                    server.enqueue(MockResponse().setResponseCode(412))
                    var reason: String? = null
                    val local = if (gateway) relay.register(url, "disc.iso", onMorePlayFailure = { reason = it })
                        else relay.register(stream, "disc.iso", { reason = it }) { error("412 must not refresh a link") }
                    for (method in listOf("GET", "HEAD", "GET")) assertEquals(412, fetch(local, method))
                    assertEquals(before + 1, server.requestCount)
                    assertTrue(reason.orEmpty().contains("412"))
                    relay.unregister(local)
                }
                val fresh = relay.register(stream, "disc.iso", refresh = null)
                server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
                assertEquals(206, fetch(fresh, "GET"))
            } finally { relay.stop() }
        }
    }

    @Test fun refusedProbeStopsBeforeTryingAnotherPrefixOrLaunching() = runBlocking {
        MockWebServer().use { server ->
            val url = server.url("/Videos/v/stream.mp4").toString()
            val probe = StreamProbe(http, "test")
            server.enqueue(MockResponse().setResponseCode(412))
            val prefixError = runCatching { probe.check(url, morePlay = true) }.exceptionOrNull()
            assertEquals(412, (prefixError as EmbyException).code)
            server.enqueue(MockResponse().setResponseCode(412))
            val error = runCatching { probe.inspectMorePlay(MorePlayStream.create(url, url, null, "test")) }.exceptionOrNull()
            assertEquals(412, (error as EmbyException).code)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun pointerBodyMustBeCompleteAndCrossOriginHeadersAreDropped() = runBlocking {
        MockWebServer().use { a -> MockWebServer().use { b ->
            val url = a.url("/film.strm").toString()
            val policy = MorePlayStream.create(url, url, headers("Authorization" to "Bearer fixture",
                "Referer" to "https://fixture.example/", "User-Agent" to "TestUA"), "default")
            val probe = StreamProbe(http, "test")
            val dest = b.url("/movie.ISO?sig=a%2Bb").toString()
            val invalid = listOf(
                MockResponse().setBody("$dest\n$dest"),
                MockResponse().setBody("#EXTM3U\n$dest"),
                MockResponse().setBody("file:///movie.ISO"),
                MockResponse().setBody(url),
                MockResponse().setChunkedBody(dest + "a".repeat(4096), 512),
                MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-9/99").setBody(dest),
            )
            for (response in invalid) {
                a.enqueue(response)
                assertNull(probe.resolvePointer(policy))
            }
            a.enqueue(MockResponse().setChunkedBody("$dest\n", 5))
            val next = requireNotNull(probe.resolvePointer(policy))
            val request = next.request("bytes=100-199")
            assertEquals(dest, request.url.toString())
            assertNull(request.header("Authorization"))
            assertNull(request.header("Referer"))
            assertEquals("TestUA", request.header("User-Agent"))
            assertEquals(0, b.requestCount)
        } }
    }

    @Test fun discHintsRequireStructuredEvidence() {
        assertTrue(DiscDescriptors.matches(udf()))
        assertFalse(DiscDescriptors.matches(udf().copyOf(3000)))
        assertFalse(DiscDescriptors.matches(byteArrayOf(1) + udf()))
        assertEquals(DiscFormat.Iso, DiscDescriptors.disposition("attachment; filename=unknown; filename*=UTF-8''Demo%2EISO"))
        val iso = ByteArray(2048)
        "CD001".toByteArray().copyInto(iso, 1)
        assertFalse(DiscDescriptors.matches(iso))
        iso[0] = 1; iso[6] = 1; iso[80] = 64; iso[87] = 64; iso[129] = 8; iso[130] = 8
        assertTrue(DiscDescriptors.matches(iso))
    }
}
