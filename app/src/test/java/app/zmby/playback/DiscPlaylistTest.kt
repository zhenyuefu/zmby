package app.zmby.playback

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.zmby.zidoo.PlayerStatusSource
import app.zmby.zidoo.ZidooResult
import app.zmby.data.MemoryCapsStore
import app.zmby.data.WebDavMapping
import app.zmby.emby.BaseItemDto
import app.zmby.emby.ClientInfo
import app.zmby.emby.EmbyClient
import app.zmby.emby.MediaSourceInfo
import app.zmby.emby.ServerSession
import app.zmby.zidoo.ZidooPlayer
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [30], application = Application::class)
class DiscPlaylistTest {
    private val bytes = ByteArray(512 * 2048)
    private fun block(number: Int) = ByteBuffer.wrap(bytes, number * 2048, 2048).slice().order(ByteOrder.LITTLE_ENDIAN)
    private fun reader() = DiscPlaylist(bytes.size.toLong()) { offset, length ->
        bytes.copyOfRange(offset.toInt(), offset.toInt() + length)
    }

    /** Minimal metadata partition, two short directory trees and unequal clip IDs in reverse order. */
    private fun fixture() {
        block(256).putShort(0, 2).putInt(16, 4096).putInt(20, 257)
        block(257).putShort(0, 5).putInt(188, 280)
        block(258).apply {
            putShort(0, 6).putInt(212, 2048).putInt(268, 2)
            put(440, 1).put(441, 6).put(446, 2).put(447, 64)
            position(451)
            put("*UDF Metadata Partition".toByteArray())
            putInt(486, 1).putInt(252, 0).putShort(256, 1)
        }
        fun entry(n: Int, start: Int, length: Int, physical: Boolean = false) {
            block(n).apply {
                putShort(0, 266).putLong(56, length.toLong()).putInt(216, length).putInt(220, start)
                putShort(34, if (physical) 1 else 0)
                putInt(212, if (physical) 16 else 8)
            }
        }
        entry(281, 20, 64 * 2048)
        block(300).putShort(0, 256).putInt(404, 1).putShort(408, 1)
        fun dir(id: Int, vararg files: Pair<String, Int>) {
            val b = block(301 + id)
            var i = 0
            for ((file, n) in files) {
                b.putShort(i, 257).put(i + 19, (1 + file.length).toByte())
                b.putInt(i + 24, n).putShort(i + 28, 1)
                b.position(i + 38)
                b.put(8).put(file.toByteArray())
                i = (b.position() + 3) and -4
            }
            entry(300 + id, id + 1, i)
        }
        dir(1, "BDMV" to 3)
        dir(3, "STREAM" to 5, "PLAYLIST" to 7, "CLIPINF" to 13)
        dir(13, "00077.clpi" to 15, "00002.clpi" to 16)
        dir(5, "00077.m2ts" to 9, "00002.m2ts" to 10)
        dir(7, "00801.mpls" to 11, "00800.mpls" to 12)
        for ((i, clip) in listOf("00077", "00002").withIndex()) {
            entry(315 + i, 115 + i, 180, true)
            block(395 + i).order(ByteOrder.BIG_ENDIAN).apply {
                put("HDMV0200".toByteArray()).putInt(80)
                putInt(56, 8).put(85, 1).put(90, 1).putInt(102, 45_000 * (2500 - i))
            }
            entry(309 + i, 125 + i, 192 * 8, true)
            block(405 + i).put(4, 0x47).put(196, 0x47)
            entry(312 - i, 110 + i, 180, true)
            block(390 + i).order(ByteOrder.BIG_ENDIAN).apply {
                put("MPLS0200".toByteArray()).putInt(40)
                putShort(46, 1).putShort(50, 68)
                position(52)
                put((clip + "M2TS").toByteArray())
                putInt(68, 45_000 * (2500 - i))
            }
        }
    }

    @Test fun secondDiscUsesRelativeEpisodeIndexAndExplicitMenuStillGetsTheImage() = runTest {
        fixture()
        block(406).put(5, 79)
        MockWebServer().use { nas ->
            nas.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/tv/second.iso") return MockResponse().setResponseCode(404)
                    val (first, last) = request.getHeader("Range")!!.removePrefix("bytes=").split('-').map { it.toInt() }
                    return MockResponse().setResponseCode(206)
                        .setHeader("Content-Range", "bytes $first-$last/${bytes.size}")
                        .setBody(Buffer().write(bytes, first, last - first + 1))
                }
            }
            nas.start()
            val http = OkHttpClient()
            val emby = EmbyClient(http, ClientInfo(device = "test", deviceId = "device", version = "1"))
            val session = ServerSession("http://127.0.0.1:1", "user", "unused", id = "owner")
            val prefs = ApplicationProvider.getApplicationContext<Application>().getSharedPreferences("disc", Context.MODE_PRIVATE)
            val store = DiscProgressStore(prefs) { it() }
            val preparer = PlaybackPreparer(emby, StreamProbe(http, "test"), MemoryCapsStore(), discProgress = store,
                webDav = { WebDavMapping.create("/media", nas.url("/tv/").toString(), "", "", true) })
            val source = MediaSourceInfo("physical", path = "/media/second.iso", container = "iso")
            val item = BaseItemDto(id = "disc", type = "Episode", parentIndexNumber = 1, indexNumber = 6,
                indexNumberEnd = 7, runTimeTicks = app.zmby.emby.msToTicks(5_000_000L), mediaSources = listOf(source))
            val play = preparer.prepare(session, item, 1234L, source.id, requestedEpisode = 7)
            try {
                assertEquals(0L, play.startPositionMs)
                assertFalse(play.menu)
                assertEquals(2_499_000L, play.runtimeMs)
                assertEquals(7, play.discEpisode?.number)
                val player = object : PlayerStatusSource {
                    override suspend fun status() = null
                    override suspend fun seekTo(positionMs: Long) = false
                }
                val monitor = PlaybackMonitor(player, play.reporter, 0L, play.runtimeMs,
                    config = play.monitorConfig(item), reportScope = this)
                monitor.finish(ZidooResult(820_000, 2_499_000, "user"))
                val saved = DiscProgressStore(prefs).records.value.values.single()
                assertEquals(820_000L, saved.positionMs)
                assertEquals(play.discEpisode, saved.key)
                assertEquals(0L, saved.resume("other", 2_499_000L, 90))
                assertEquals(0L, saved.resume(source.id, 2_400_000L, 90))
                assertTrue(play.launch.uri.endsWith(".m2ts"))
                val req = Request.Builder().url(play.launch.uri).header("Range", "bytes=4-5").build()
                http.newCall(req).execute().use { assertArrayEquals(byteArrayOf(71, 79), it.body!!.bytes()) }
            } finally { play.releaseRelay() }
            val resume = preparer.prepare(session, item, 820_000L, source.id, requestedEpisode = 7)
            try {
                assertEquals(820_000, resume.launch.extras[ZidooPlayer.EXTRA_POSITION])
                assertEquals(820_000L, resume.startPositionMs)
            } finally { resume.releaseRelay() }
            for ((number, position) in listOf(6 to 820_000L, 7 to 0L)) {
                val fresh = preparer.prepare(session, item, position, source.id, requestedEpisode = number)
                try { assertEquals(0L, fresh.startPositionMs) } finally { fresh.releaseRelay() }
            }
            val menu = preparer.prepare(session, item, 820_000L, source.id, bluRayMenu = true, requestedEpisode = 7)
            try {
                assertTrue(menu.monitorConfig(item).multipleTitles)
                assertNull(menu.discEpisode)
                assertEquals(0L, menu.startPositionMs)
                assertTrue(menu.launch.uri.endsWith(".iso"))
                assertEquals(true, menu.launch.extras[ZidooPlayer.EXTRA_BLURAY_MENU])
            } finally { menu.releaseRelay() }
            block(390).put(0, 0) // broken MPLS, automatic fallback must ignore the saved position too
            val fallback = preparer.prepare(session, item, 820_000L, source.id, requestedEpisode = 7)
            try {
                assertTrue(fallback.menu)
                assertTrue(fallback.monitorConfig(item).multipleTitles)
                assertNull(fallback.discEpisode)
                assertEquals(0L, fallback.startPositionMs)
            } finally { fallback.releaseRelay() }
            assertEquals(820_000L, store.records.value.values.single().positionMs)
            play.reporter.finish(2_499_000, true)
            val completed = DiscProgressStore(prefs).records.value.values.single()
            assertEquals(7, completed.key.number)
            assertTrue(completed.played)
            assertEquals(0L, completed.positionMs)
        }
    }

    @Test fun orderUsesPlaylistNotClipNumberOrDuration() {
        fixture()
        assertEquals("00077", reader().select(2, 0).stream)
        val second = reader().select(2, 1)
        assertEquals(801, second.playlist)
        assertEquals(406L * 2048, second.region.offset)
        assertEquals(2499000L, second.durationMs)
    }

    @Test fun mismatchedCountMultiPartAndUnrecordedMediaDoNotSelectAnEpisode() {
        fixture()
        assertThrows(IllegalArgumentException::class.java) { reader().select(3, 1) }
        block(390).order(ByteOrder.BIG_ENDIAN).putShort(46, 2)
        assertThrows(IllegalArgumentException::class.java) { reader().select(2, 0) }
        fixture()
        block(395).order(ByteOrder.BIG_ENDIAN).putInt(98, 3000)
        assertThrows(IllegalArgumentException::class.java) { reader().select(2, 0) }
        fixture()
        block(310).putInt(216, -1)
        assertThrows(IllegalArgumentException::class.java) { reader().select(2, 0) }
    }
}
