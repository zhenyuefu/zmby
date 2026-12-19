package app.zmby.playback

import app.zmby.data.MemoryCapsStore
import app.zmby.data.WebDavMapping
import app.zmby.emby.*
import kotlinx.coroutines.test.runTest
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class WebDavPlaybackTest {
    private val http = OkHttpClient()
    private fun mapping(url: String, enabled: Boolean = true) =
        WebDavMapping.create("/mnt/tv/", url, "reader", "local-test", enabled)

    @Test fun mapsSegmentsOnlyAndNeverReusesCredentialsOnAnotherHost() {
        val m = mapping("https://example.org/video")
        assertEquals("https://example.org/video/%E5%89%A7%20%23%25/a%3Fb.iso", m.request("/mnt/tv/剧 #%/a?b.iso")!!.url.toString())
        assertNull(m.request("/mnt/tv2/a.iso"))
        assertNull(m.request("https://example.org/mnt/tv/a.iso"))
        assertNull(mapping("https://example.org/", false).request("/mnt/tv/a.iso"))
        assertThrows(IllegalArgumentException::class.java) { m.request("/mnt/tv/../a.iso") }
        assertThrows(IllegalArgumentException::class.java) { mapping("https://" + "u:p@example.org/") }
        assertThrows(IllegalArgumentException::class.java) { WebDavMapping.create("/a", "https://example.net", "reader", "", true, m) }
        val same = WebDavMapping.create("/a", m.directory, "reader", "", true, m)
        assertEquals(Credentials.basic("reader", "local-test"), same.request("/a/x")!!.header("Authorization"))
    }

    @Test fun selectedFileBypassesEmbyAndOnlyLocalRelayGetsThePassword() = runTest {
        MockWebServer().use { dav ->
            dav.start()
            fun bytes(i: Int, s: String) = dav.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes $i-${i + s.length - 1}/12").setBody(s))
            bytes(0, "a")
            bytes(7, "hij")
            val client = EmbyClient(http, ClientInfo(device = "test", deviceId = "device", version = "1"))
            val preparer = PlaybackPreparer(client, StreamProbe(http, "test"), MemoryCapsStore(),
                webDav = { if (it == "server") mapping(dav.url("/root/").toString()) else null })
            val session = ServerSession("http://127.0.0.1:1", "user", "emby-test", id = "server")
            val src = MediaSourceInfo("two", path = "/mnt/tv/a.mkv", container = "mkv")
            val item = BaseItemDto(id = "movie", type = "Movie", mediaSources = listOf(src.copy(id = "one", path = "/else/b.mkv"), src))
            val prepared = preparer.prepare(session, item, 0, src.id)
            try {
                assertTrue(prepared.mapped)
                val url = prepared.launch.uri
                assertTrue(url.startsWith("http://127.0.0.1:") && url.endsWith(".mkv"))
                assertFalse(url.contains("reader") || url.contains("local-test") || url.contains("emby-test"))
                val request = Request.Builder().url(url)
                http.newCall(request.head().build()).execute().use { assertEquals("12", it.header("Content-Length")) }
                http.newCall(request.get().header("Range", "bytes=7-9").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("hij", it.body!!.string())
                }
                http.newCall(request.header("Range", "bytes=12-").build()).execute().use { assertEquals(416, it.code) }
                assertEquals(2, dav.requestCount)
                for (expected in listOf("bytes=0-0", "bytes=7-9")) {
                    val req = dav.takeRequest()
                    assertEquals("/root/a.mkv", req.path)
                    assertEquals(expected, req.getHeader("Range"))
                    assertEquals(Credentials.basic("reader", "local-test"), req.getHeader("Authorization"))
                    assertNull(req.getHeader("X-Emby-Token"))
                }
            } finally { prepared.releaseRelay() }
        }
    }

    @Test fun sectionIsRebasedAndRedirectsAndWrongRangesAreRejected() {
        MockWebServer().use { server ->
            server.start()
            val req = mapping(server.url("/").toString()).request("/mnt/tv/a.iso")!!
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")))
            RangeFile(req).use { reader -> assertThrows(MappedPlaybackError::class.java) { reader.open() } }
            assertEquals(1, server.requestCount)
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 1-1/99").setBody("a"))
            RangeFile(req).use { reader -> assertThrows(java.io.IOException::class.java) { reader.open() } }
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 0-0/99").setBody("a"))
            server.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 46-47/99").setBody("xy"))
            RangeFile(req).use { reader ->
                reader.open()
                val url = reader.serve(FileRegion(38, 10), "m2ts")
                http.newCall(Request.Builder().url(url).header("Range", "bytes=-2").build()).execute().use {
                    assertEquals("bytes 8-9/10", it.header("Content-Range"))
                    assertEquals("xy", it.body!!.string())
                }
            }
        }
    }
}
