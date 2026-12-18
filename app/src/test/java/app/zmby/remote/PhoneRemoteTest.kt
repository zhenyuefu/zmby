package app.zmby.remote

import app.zmby.data.SegmentProvider
import app.zmby.data.ServerConfig
import app.zmby.data.ServerLine
import app.zmby.data.ServerStatus
import app.zmby.emby.BaseItemDto
import app.zmby.emby.MediaSourceInfo
import app.zmby.emby.MediaStream
import app.zmby.playback.TrackChoice
import app.zmby.segments.ManualMarks
import app.zmby.segments.SegmentKind
import app.zmby.ui.screens.Version
import app.zmby.zidoo.ZidooStatusApi
import app.zmby.zidoo.ZidooTracks
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PhoneRemoteTest {
    @Test fun singleUsePairingRotationReplayAndRevocation() {
        val access = RemoteAccess { 10L }
        assertFalse(access.accepts(null))
        assertNull(access.pair("wrong"))
        val code = access.showQr()
        val token = requireNotNull(access.pair(code))
        assertNull(access.pair(code))
        assertFalse(access.accepts(code))
        assertTrue(access.accepts(token, 5))
        assertFalse(access.accepts(token, 4))
        assertFalse(access.accepts(token, 5))
        assertTrue(access.accepts(token))
        access.revoke()
        assertFalse(access.accepts(token, 6))
    }

    @Test fun expiryIsCheckedDuringRequestsEvenBeforeCleanup() {
        var now = 0L
        val expired = RemoteAccess { now }
        val code = expired.showQr()
        now += 300_000
        assertNull(expired.pair(code))
        val active = RemoteAccess { now }
        val token = active.pair(active.showQr())
        now += 1_799_000
        assertTrue(active.accepts(token))
        now += 1_800_000
        assertFalse(active.accepts(token))
    }

    @Test fun rescanCanBeCancelledOrExpireWithoutRevokingTheController() {
        var now = 0L
        val access = RemoteAccess { now }
        val first = access.pair(access.showQr())
        val cancelled = access.showQr()
        access.hideQr()
        assertNull(access.pair(cancelled))
        val expired = access.showQr()
        now += RemoteAccess.INVITE_MS
        assertNull(access.pair(expired))
        assertTrue(access.accepts(first, 100))
        val qr = access.showQr()
        assertTrue(access.accepts(first, 101))
        val second = access.pair(qr)
        assertFalse(access.accepts(first, 102))
        assertTrue(access.accepts(second, 1))
        assertNull(access.pair(qr))
    }

    @Test fun browserLinkIsSingleUseAndCannotOutliveItsController() {
        var now = 0L
        val access = RemoteAccess { now }
        val first = access.pair(access.showQr())
        val expired = access.browserLink()
        now += RemoteAccess.INVITE_MS
        assertNull(access.pair(expired, true))
        val oldLink = access.browserLink()
        val link = access.browserLink()
        val qr = access.showQr()
        assertNull(access.pair(oldLink, true))
        assertNull(access.pair(link))
        assertNull(access.pair(qr, true))
        assertTrue(access.accepts(first, 42))
        val browser = access.pair(link, true)
        assertTrue(access.accepts(browser, 1))
        assertFalse(access.accepts(first, 43))
        assertNull(access.pair(link, true))
        assertNull(access.pair(qr))
        val another = access.browserLink()
        val replacement = access.pair(access.showQr())
        assertNull(access.pair(another, true))
        assertTrue(access.accepts(replacement))
        val last = access.browserLink()
        access.revoke()
        assertNull(access.pair(last, true))
    }

    @Test fun handlesAreNeverReusedAndTracksBelongToSelectedCopy() {
        fun version(id: String, index: Int): Version {
            val line = ServerLine("l", "mock", "http://127.0.0.1")
            val config = ServerConfig(id, id, listOf(line), line.id, "mock", "mock")
            return Version(ServerStatus(config, 0), BaseItemDto("same"), MediaSourceInfo("same",
                mediaStreams = listOf(MediaStream(index, "Audio"), MediaStream(index + 1, "Subtitle"))))
        }
        val versions = Options<Version>()
        val first = versions.add(version("a", 10))
        val second = versions.add(version("b", 20))
        val data = json("audio" to 20, "sub" to 21)
        assertEquals("b", versions[second].ref.server)
        assertEquals(TrackChoice(20, 21), trackChoice(versions[second], data))
        assertThrows(RemoteError::class.java) { trackChoice(versions[first], data) }
        assertEquals(ZidooTracks.SUBTITLE_OFF, trackChoice(versions[first], json("sub" to ZidooTracks.SUBTITLE_OFF)).subtitle)
        versions.clear()
        versions.add(version("c", 20))
        assertThrows(RemoteError::class.java) { versions[second] }
    }

    @Test fun independentSourceAndManualMarks() {
        val intro = SegmentKind.Intro
        val credits = SegmentKind.Credits
        val marks = ManualMarks().edit(intro, "emby", 0, null).edit(credits, "manual", 90000, 100000)
        assertEquals(SegmentProvider.Emby, marks.sources[intro])
        val changed = marks.edit(intro, "manual", 10000, 100000)
        assertNull(changed.sources[intro])
        assertEquals(90000L, changed.creditsStartMs)
        assertNull(changed.edit(intro, "auto", 0, null).introEndMs)
        assertThrows(RemoteError::class.java) { changed.edit(credits, "manual", 10000, 100000) }
    }

    @Test fun playerUsesExplicitStatusAndHonoursRefusal() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("""{"status":200}"""))
            server.enqueue(MockResponse().setBody("""{"status":806}"""))
            val api = ZidooStatusApi(OkHttpClient(), server.url("/").toString().trimEnd('/'))
            assertTrue(api.setPlaying(false))
            assertFalse(api.setPlaying(true))
            assertEquals("/ZidooVideoPlay/changeStatus?status=0", server.takeRequest().path)
            assertEquals("/ZidooVideoPlay/changeStatus?status=1", server.takeRequest().path)
        }
    }
}
