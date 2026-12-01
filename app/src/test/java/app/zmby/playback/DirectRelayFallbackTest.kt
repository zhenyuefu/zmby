package app.zmby.playback

import app.zmby.data.MemoryCapsStore
import app.zmby.data.Override
import app.zmby.emby.BaseItemDto
import app.zmby.emby.ClientInfo
import app.zmby.emby.EmbyClient
import app.zmby.emby.ServerSession
import app.zmby.emby.UaMode
import app.zmby.emby.UaSetting
import app.zmby.zidoo.ZidooPlayer
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList

class DirectRelayFallbackTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun ordinaryStrmSharesInspectionAndPlaybackStillGetsFreshInfo() = runTest {
        MockWebServer().use { server ->
            server.start()
            val http = OkHttpClient()
            val session = ServerSession(server.url("/").toString(), "u", "token", id = "owner")
            val caps = MemoryCapsStore()
            caps.update(session.capsKey) { it.copy(rangePrefix = "", streamCheckedAt = System.currentTimeMillis()) }
            val preparer = PlaybackPreparer(EmbyClient(http, ClientInfo(device = "test", deviceId = "d", version = "1")),
                StreamProbe(http, "test"), caps)
            val shown = app.zmby.emby.MediaSourceInfo(id = "v", path = "movie.strm")
            fun info(path: String) = MockResponse().setBody("""{"MediaSources":[{"Id":"v","Path":"movie.strm","DirectStreamUrl":"$path"}]}""")
            server.enqueue(info("/preview"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/movie.mkv"))
            server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
            kotlinx.coroutines.coroutineScope { repeat(2) { launch { preparer.inspectSelectedDisc(session, "film", shown) } } }
            preparer.inspectSelectedDisc(session, "film", shown)
            assertEquals(3, server.requestCount)
            server.enqueue(info("/fresh?signature=second"))
            val result = preparer.prepare(session, BaseItemDto(id = "film"), 0, "v")
            assertEquals(server.url("/fresh?signature=second").toString(), result.launch.uri)
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun `disc alias keeps the original redirect URL and byte range`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val http = OkHttpClient()
            val relay = StreamRelay(http, "zmby/test")
            try {
                val session = ServerSession(server.url("/").toString(), "user", "token")
                val caps = MemoryCapsStore()
                caps.update(session.capsKey) { it.copy(rangePrefix = "", streamCheckedAt = System.currentTimeMillis()) }
                val preparer = PlaybackPreparer(EmbyClient(http, ClientInfo(device = "test", deviceId = "test", version = "test")), StreamProbe(http, "zmby/test"), caps, relay)
                server.enqueue(MockResponse().setBody("""{"MediaSources":[{"Id":"disc","Container":"blurayiso","DirectStreamUrl":"/original.blurayiso?signature=keep"}]}"""))
                val playback = preparer.prepare(session, BaseItemDto(id = "film"), 0, "disc", bluRayMenu = true)
                server.takeRequest()
                assertTrue(playback.launch.uri.endsWith("/disc.iso"))
                assertEquals("video/*", playback.launch.mimeType)
                assertEquals(true, playback.launch.extras[ZidooPlayer.EXTRA_BLURAY_MENU])
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/signed/object?signature=keep2"))
                server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 4096-4099/99999").setBody("disc"))
                val request = Request.Builder().url(playback.launch.uri).header("Range", "bytes=4096-4099").build()
                http.newCall(request).execute().use { assertEquals(206, it.code); assertEquals("disc", it.body!!.string()) }
                val original = server.takeRequest().requestUrl!!
                assertEquals("/original.blurayiso", original.encodedPath)
                assertEquals("signature=keep", original.encodedQuery)
                val signed = server.takeRequest()
                assertEquals("/signed/object?signature=keep2", signed.path)
                assertEquals("bytes=4096-4099", signed.getHeader("Range"))
                playback.releaseRelay()
            } finally { relay.stop() }
        }
    }

    @Test fun `selected strm learns disc from final redirect and playback reuses only its format`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val http = OkHttpClient()
            val relay = StreamRelay(http, "test")
            try {
                val session = ServerSession(server.url("/").toString(), "u", "token", id = "owner")
                val caps = MemoryCapsStore()
                caps.update(session.capsKey) { it.copy(rangePrefix = "", streamCheckedAt = System.currentTimeMillis()) }
                val preparer = PlaybackPreparer(EmbyClient(http, ClientInfo(device = "test", deviceId = "d", version = "1")),
                    StreamProbe(http, "test"), caps, relay)
                val info = """{"MediaSources":[{"Id":"v","Path":"movie.strm","DirectStreamUrl":"/original?signature=one"}]}"""
                server.enqueue(MockResponse().setBody(info))
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/hop"))
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/Movie%2Eiso?sig=two"))
                server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
                preparer.inspectSelectedDisc(session, "film", app.zmby.emby.MediaSourceInfo(id = "v", path = "movie.strm"))
                val format = app.zmby.media.DiscFormat.Iso
                assertEquals(mapOf("owner:film:v" to format), preparer.discFormats.value)
                server.takeRequest()
                assertEquals("/original?signature=one", server.takeRequest().path)
                server.takeRequest()
                assertEquals("bytes=0-0", server.takeRequest().getHeader("Range"))
                server.enqueue(MockResponse().setBody(info))
                val playback = preparer.prepare(session, BaseItemDto(id = "film"), 0, "v", bluRayMenu = true)
                assertTrue(playback.launch.uri.endsWith("/disc.iso"))
                assertEquals(true, playback.launch.extras[ZidooPlayer.EXTRA_BLURAY_MENU])
                assertEquals(180_000L, MonitorConfig.forDisc(playback.disc).startupTimeoutMs)
                assertEquals(5, server.requestCount)
                playback.releaseRelay()
            } finally { relay.stop() }
        }
    }

    @Test fun `play before preview uses the chosen source hint and retries unconfirmed redirects`() = runTest {
        MockWebServer().use { server ->
            server.start()
            val http = OkHttpClient()
            val relay = StreamRelay(http, "test")
            try {
                val session = ServerSession(server.url("/").toString(), "u", "token", id = "owner")
                val preparer = PlaybackPreparer(EmbyClient(http, ClientInfo(device = "test", deviceId = "d", version = "1")),
                    StreamProbe(http, "test"), MemoryCapsStore(), relay)
                val info = """{"MediaSources":[{"Id":"v","Path":"movie.strm","DirectStreamUrl":"/object?sig=one"}]}"""
                val version = app.zmby.emby.MediaSourceInfo(id = "v", name = "电影.iso")
                server.enqueue(MockResponse().setBody(info))
                val fromDetail = preparer.prepare(session, BaseItemDto(id = "detail", mediaSources = listOf(version)), 0, "v")
                assertTrue(fromDetail.launch.uri.endsWith("/disc.iso"))
                assertNull(fromDetail.launch.extras[ZidooPlayer.EXTRA_BLURAY_MENU])
                fromDetail.releaseRelay()

                server.enqueue(MockResponse().setBody(info))
                server.enqueue(MockResponse().setResponseCode(503))
                val item = BaseItemDto(id = "other")
                val ordinary = preparer.prepare(session, item, 0, "v")
                assertNull(ordinary.disc)
                assertEquals(server.url("/object?sig=one").toString(), ordinary.launch.uri)

                server.enqueue(MockResponse().setBody(info))
                server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/disc.iso"))
                server.enqueue(MockResponse().setResponseCode(206).setBody("x"))
                val discovered = preparer.prepare(session, item, 0, "v")
                assertTrue(discovered.launch.uri.endsWith("/disc.iso"))
                assertEquals(app.zmby.media.DiscFormat.Iso, discovered.disc)
                discovered.releaseRelay()
            } finally { relay.stop() }
        }
    }

    @Test fun `all login identities and redirects start direct and retry only once with the same source`() = runTest {
        val server = MockWebServer()
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return when {
                    request.path!!.contains("PlaybackInfo") -> MockResponse().setBody("""
                        {"PlaySessionId":"play-session","MediaSources":[
                          {"Id":"selected","Container":"mkv","DirectStreamUrl":"/video.mkv","RunTimeTicks":10000000000,
                           "MediaStreams":[{"Index":1,"Type":"Audio","Language":"eng"},{"Index":2,"Type":"Audio","Language":"chi"},{"Index":3,"Type":"Subtitle","Codec":"srt","IsExternal":true}],
                           "DefaultAudioStreamIndex":1},
                          {"Id":"other","Container":"mp4","DirectStreamUrl":"/wrong.mp4"}]}
                    """.trimIndent())
                    request.path!!.startsWith("/video.mkv") -> MockResponse().setResponseCode(206).setBody("video")
                    else -> MockResponse().setBody("{}")
                }
            }
        }
        server.start()
        val http = OkHttpClient()
        val relay = StreamRelay(http, "zmby/test")
        try {
            val client = EmbyClient(http, ClientInfo(device = "test", deviceId = "test", version = "test", officialAgent = "Dalvik/test"))
            val caps = MemoryCapsStore()
            val files = DirectoryPlaybackStore(temporary.newFolder())
            val subtitles = LocalStrmPreparer(files, { "1\n00:00:01,000 --> 00:00:02,000\nhello\n".toByteArray() })
            val preparer = PlaybackPreparer(client, StreamProbe(http, "zmby/test"), caps, relay, subtitles)
            val item = BaseItemDto(id = "item", runTimeTicks = 10000000000)
            for (ua in listOf(UaSetting(), UaSetting(detected = UaMode.Official), UaSetting(mode = UaMode.Official), UaSetting(mode = UaMode.Custom, custom = "Custom/test"))) {
                for (redirects in listOf(false, true)) for (delivery in ZidooPlayer.SubtitleDelivery.entries) {
                    val session = ServerSession(server.url("/").toString(), "user", "token", serverId = "owner", ua = ua)
                    caps.update(session.capsKey) { it.copy(rangePrefix = "", streamCheckedAt = System.currentTimeMillis(), redirects = redirects) }
                    val direct = preparer.prepare(session, item, 123_000, "selected", picked = TrackChoice(audio = 2, subtitle = 3), subtitles = delivery)
                    assertEquals(server.url("/video.mkv?api_key=token").toString(), direct.local?.strm?.readText()?.trim() ?: direct.launch.uri)
                    val subtitleBytes = direct.local?.subtitle?.readBytes()
                    direct.local?.let { subtitles.release(it) }
                    val retry = requireNotNull(direct.retryWithRelay)
                    val playbackInfoCount = requests.count { it.path!!.contains("PlaybackInfo") }
                    val forwarded = retry(125_000)
                    val forwardedUrl = forwarded.local?.strm?.readText()?.trim() ?: forwarded.launch.uri
                    try {
                        assertTrue(forwardedUrl.startsWith("http://127.0.0.1:"))
                        if (subtitleBytes != null) assertArrayEquals(subtitleBytes, forwarded.local!!.subtitle!!.readBytes())
                        assertNull(forwarded.retryWithRelay)
                        assertEquals(125_000, forwarded.startPositionMs)
                        assertEquals(direct.launch.extras.filterKeys { it != ZidooPlayer.EXTRA_POSITION }, forwarded.launch.extras.filterKeys { it != ZidooPlayer.EXTRA_POSITION })
                        assertEquals(playbackInfoCount, requests.count { it.path!!.contains("PlaybackInfo") })
                        http.newCall(Request.Builder().url(forwardedUrl).build()).execute().use { assertEquals("video", it.body!!.string()) }
                        assertEquals(client.identity(session).userAgent, requests.last { it.path!!.startsWith("/video.mkv") }.getHeader("User-Agent"))
                        // Reports still identify the owning item/source and original Emby session.
                        forwarded.reporter.start(125_000)
                        val report = requests.last().body.readUtf8()
                        assertTrue(report.contains("selected")); assertTrue(report.contains("play-session")); assertTrue(report.contains("item"))
                    } finally { forwarded.releaseRelay(); forwarded.local?.let { subtitles.release(it) } }
                    http.newCall(Request.Builder().url(forwardedUrl).build()).execute().use { assertEquals(404, it.code) }
                    try { retry(123_000); fail("second relay attempt allowed") } catch (_: IllegalStateException) { }
                }
            }
            val session = ServerSession(server.url("/").toString(), "user", "token")
            for (mode in listOf(Override.Off, Override.On)) {
                caps.update(session.capsKey) { it.copy(relay = mode, rangePrefix = "", streamCheckedAt = System.currentTimeMillis()) }
                val fixed = preparer.prepare(session, item, 0, "selected")
                assertNull(fixed.retryWithRelay)
                assertEquals(mode == Override.On, fixed.launch.uri.startsWith("http://127.0.0.1:") && !fixed.launch.uri.startsWith(server.url("/").toString()))
                fixed.releaseRelay()
            }
        } finally {
            relay.stop()
            http.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
