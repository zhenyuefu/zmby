package app.zmby.remote

import app.zmby.ZmbyApp
import app.zmby.data.ServerConfig
import app.zmby.data.ServerLine
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = ZmbyApp::class)
class PhonePreferencesTest {
    @Test fun pairedEditsAreScopedAndNeverEchoSecrets() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as ZmbyApp
        withTimeout(12000) {
            while (!app.ready.value) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                delay(25)
            }
        }
        val prefs = PhonePreferences(app) {}
        val line = ServerLine("line", "Mock", "https://emby.example.org")
        for (id in listOf("a", "b")) {
            app.registry.add(ServerConfig(id, id, listOf(line), line.id, id, "private-token-$id"))
        }
        val input = json("server" to "a", "enabled" to true, "prefix" to "/media",
            "directory" to "https://nas.example.org/media/", "username" to "demo", "password" to "private-password")
        val result = prefs.handle("saveWebDav", input)
        assertFalse(result.toString().contains("private-"))
        assertFalse(result.getJSONObject("dav").has("password"))
        assertTrue(result.getJSONObject("dav").getBoolean("enabled"))
        prefs.handle("saveWebDav", input.put("password", "").put("prefix", "/shows"))
        assertEquals(okhttp3.Credentials.basic("demo", "private-password"),
            app.webDav.read("a")?.request("/shows/mock.iso")?.header("Authorization"))
        assertNull(app.webDav.read("b"))
        assertTrue(runCatching {
            prefs.handle("saveWebDav", input.put("directory", "https://other.example.org/"))
        }.exceptionOrNull() is RemoteError)
        assertEquals("https://nas.example.org/media/", app.webDav.read("a")?.directory)
        val settings = app.settings
        settings.tmdbToken.set("private-tmdb")
        settings.danmuAppSecret.set("private-danmu")
        settings.proxyPassword.set("private-proxy")
        val snapshot = prefs.handle("settings", json())
        assertFalse(snapshot.toString().contains("private-"))
        val rows = snapshot.getJSONArray("settings")
        val keys = (0 until rows.length()).map { rows.getJSONObject(it).getString("key") }
        assertEquals(keys.distinct(), keys)
        prefs.handle("saveSetting", json("key" to settings.danmu.key, "value" to "false"))
        assertFalse(settings.danmu.value)
        assertTrue(runCatching { prefs.handle("saveSetting", json("key" to "unknown", "value" to "true")) }.isFailure)
        prefs.handle("saveWebDav", json("server" to "a", "remove" to true))
        assertNull(app.webDav.read("a"))
    }
}
