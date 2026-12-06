package app.zmby.data

import app.zmby.log.LanServer
import app.zmby.log.ZLog
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class PhoneInputTest {
    private val lan = LanServer(ports = listOf(0), bind = InetAddress.getLoopbackAddress())
    private val http = OkHttpClient()
    private val saved = mutableListOf<String>()
    private var now = 1_000L
    private val session = InputSession(
        lan, InputField.TmdbToken,
        validate = { v -> if (v.startsWith("good")) null else "TMDB 不认这个令牌" },
        save = { saved += it },
        clock = { now },
    )
    private fun call(code: String = session.code, path: String = "", body: String? = null): Pair<Int, String> {
        val b = Request.Builder().url("http://127.0.0.1:${lan.port}/input/$code$path")
        if (body != null) b.post(body.toRequestBody())
        return http.newCall(b.build()).execute().use { it.code to it.body!!.string() }
    }
    @After fun close() { session.close(); lan.stop() }

    @Test fun phoneAddsALineToTheDisplayedServer() {
        val reg = ServerRegistry(MemoryRegistryStore())
        val line = ServerLine("l", "<主线路>", "https://demo.example/emby?token=hidden")
        reg.add(ServerConfig("a", "家里", listOf(line), line.id, "u", "private-token"))
        val input = InputSession(lan, InputField.ServerLine, { reg.addLine("a", it) }, {},
            lineContext = { reg.get("a")!!.config.phoneLines() })
        try {
            input.open()
            val page = call(input.code).second
            assertTrue(page.contains("家里") && page.contains("&lt;主线路&gt; · https://demo.example/emby（当前）"))
            assertFalse(page.contains("token=hidden") || page.contains("private-token"))
            assertTrue(call(input.code, body = "ftp://invalid").second.contains("有效"))
            assertTrue(call(input.code, body = "cdn.example:8096").second.contains(""""ok":true"""))
            assertTrue(call(input.code, body = "cdn.example:8096").second.contains("已存在"))
            assertTrue(call(input.code).second.contains("http://cdn.example:8096"))
        } finally { input.close() }
    }

    @Test fun `mirror form prefills public domain and commits only an accepted submission including empty`() {
        val field = InputField.UpdateMirror
        val input = InputSession(lan, field, { app.zmby.update.DownloadMirror.error(it) }, { saved += it },
            initialMirror = "https://mirror.example")
        try {
            input.open()
            val page = call(code = input.code).second
            assertTrue(page.contains("https://mirror.example</textarea>"))
            app.zmby.update.DownloadMirror.presets.forEach { assertTrue(page.contains("data-domain=\"$it\"")) }
            assertTrue(saved.isEmpty())
            assertTrue(call(code = input.code, body = "invalid/path").second.contains("\"ok\":false"))
            assertTrue(call(code = input.code, body = "ghfast.top").second.contains("\"ok\":true"))
            assertTrue(call(code = input.code, body = "").second.contains("\"ok\":true"))
            assertEquals(listOf("ghfast.top", ""), saved)
        } finally { input.close() }
    }

    @Test fun `the value is checked, saved once and never logged`() {
        ZLog.sink = { _, _, _ -> }
        session.open()
        val since = ZLog.buffer.lastSeq
        val (pageStatus, page) = call()
        assertEquals(200, pageStatus)
        assertTrue(page.contains("API 读取访问令牌") && page.contains("保存到电视"))
        val refused = call(body = "bad-secret-value-123456")
        assertTrue(refused.second.contains("\"ok\":false") && refused.second.contains("不认"))
        assertTrue(saved.isEmpty())
        assertTrue(session.state.value is InputState.Failed)
        val ok = call(body = "  good-secret\n-value-123456  ")
        assertTrue(ok.second.contains("\"ok\":true"))
        assertEquals(listOf("good-secret-value-123456"), saved)
        assertEquals(InputState.Saved, session.state.value)
        assertFalse(ZLog.buffer.since(since).any { "secret-value" in it.message })
    }

    @Test fun `status polls do not extend the page but an accepted value does`() {
        session.open()
        now += 60_000
        assertEquals(200, call(path = "/ping").first)
        assertEquals(1_000L + ImportSession.SESSION_MS, session.expiresAt.value)
        assertTrue(session.state.value is InputState.Opened)
        call(body = "bad")
        assertEquals(now + ImportSession.SESSION_MS, session.expiresAt.value)
        now += ImportSession.SESSION_MS + 1
        assertEquals(410, call(path = "/ping").first)
    }

    @Test fun `wrong codes are limited and a closed page serves nothing`() {
        session.open()
        val wrong = if (session.code == "123456") "654321" else "123456"
        repeat(4) { assertEquals(403, call(wrong).first) }
        assertEquals(429, call(wrong).first)
        assertEquals(429, call().first)
        session.close()
        assertEquals(404, call(path = "/ping").first)
    }

    @Test fun `values are cleaned per field`() {
        assertEquals("abc", InputSession.clean(" a b\nc ", InputField.TmdbToken))
        assertEquals("Mozilla/5.0 (Linux)", InputSession.clean("\n Mozilla/5.0 (Linux) \nsecond line", InputField.UserAgent))
        assertNull(InputSession.checkUserAgent("Mozilla/5.0 (Linux; Android 11)"))
        assertTrue(InputSession.checkUserAgent("浏览器") != null)
        assertTrue(InputSession.checkUserAgent("x".repeat(513)) != null)
    }

    @Test fun `danmu phone pages save each field without exposing the value in page or log`() {
        val fields = mapOf(InputField.DanmuApiBase to "http://127.0.0.1:8096/private-path",
            InputField.DanmuAppId to "example-app-id", InputField.DanmuAppSecret to "example-private-secret")
        for ((field, value) in fields) {
            val input = InputSession(lan, field, validate = {
                if (field == InputField.DanmuApiBase) app.zmby.danmu.DanmuEndpoint.checkBase(it)
                else app.zmby.danmu.DanmuEndpoint.checkCredential(it)
            }, save = { saved += it })
            try {
                input.open()
                val since = ZLog.buffer.lastSeq
                val page = call(code = input.code).second
                assertTrue(page.contains(field.title) && page.contains("保存到电视"))
                assertTrue(page.contains("class=\"masked\""))
                assertFalse(page.contains(value))
                assertTrue(call(code = input.code, body = " $value ").second.contains("\"ok\":true"))
                assertEquals(value, saved.last())
                assertFalse(ZLog.buffer.since(since).any { value in it.message })
            } finally { input.close() }
        }
    }

    @Test fun `danmu addresses preserve token paths and reject malformed addresses without echoing them`() {
        val good = "https://danmu.example/private-token/path/"
        assertEquals(good, InputSession.clean(" $good\n", InputField.DanmuApiBase))
        assertNull(app.zmby.danmu.DanmuEndpoint.checkBase(good))
        val withCredentials = "https://danmu.example".toHttpUrl().newBuilder()
            .username("example-user").password("example-password").build().toString()
        for (bad in listOf("ftp://danmu.example", withCredentials, "https://danmu.example/?token=secret", "https://danmu.example/#secret", "https://danmu.example/white space")) {
            val error = app.zmby.danmu.DanmuEndpoint.checkBase(bad)
            assertTrue(error != null)
            assertFalse(error!!.contains(bad))
        }
        assertNull(app.zmby.danmu.DanmuEndpoint.checkCredential("example-secret"))
        assertTrue(app.zmby.danmu.DanmuEndpoint.checkCredential("x".repeat(2049)) != null)
    }
}
