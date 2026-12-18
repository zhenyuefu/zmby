package app.zmby.playback

import app.zmby.zidoo.PlayerStatusSource
import app.zmby.zidoo.ZidooResult
import app.zmby.zidoo.ZidooStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackMonitorTest {
    @Test fun phoneControlsNeedRecentStatusFromThisPlayback() = runTest {
        val player = FakePlayer().apply { status = playing(1_000) }
        val monitor = PlaybackMonitor(player, Recorder(), 0, 9_000_000, reportScope = this,
            now = { testScheduler.currentTime })
        assertEquals(null, monitor.remoteSample())
        val job = launch { monitor.watch() }
        advanceTimeBy(500)
        assertEquals(1_000L, monitor.remoteSample()?.positionMs)
        player.status = null
        advanceTimeBy(1000)
        assertEquals(null, monitor.remoteSample())
        player.status = playing(2_000)
        advanceTimeBy(1000)
        assertEquals(2_000L, monitor.remoteSample()?.positionMs)
        player.status = playing(4_000, "different")
        advanceTimeBy(1000)
        assertEquals(null, monitor.remoteSample())
        job.cancel()
        monitor.finish(null)
    }

    @Test fun warmsNextDetailsOnlyOnceInTheFinalTwoMinutes() = runTest {
        var count = 0
        val player = FakePlayer().apply { status = playing(1_000) }
        val monitor = PlaybackMonitor(player, Recorder(), 0, 9_000_000, reportScope = this, nearEnd = { count++ })
        val job = launch { monitor.watch() }
        advanceTimeBy(2_000)
        assertEquals(0, count)
        player.status = playing(8_900_000)
        advanceTimeBy(4_000)
        assertEquals(1, count)
        job.cancel()
        monitor.finish(null)
    }

    @Test fun oneTitleFinishingDoesNotReportTheDiscWatched() = runTest {
        val player = FakePlayer().apply { status = playing(1000).copy(durationMs = 2_400_000) }
        val reporter = Recorder()
        val config = MonitorConfig.forDisc(app.zmby.media.DiscFormat.Iso, bluRayMenu = true, multiEpisode = true)
        val monitor = PlaybackMonitor(player, reporter, 0, 9_600_000, config = config, reportScope = this,
            now = { testScheduler.currentTime })
        val job = launch { monitor.watch() }
        advanceTimeBy(12_000)
        assertTrue(monitor.started)
        job.cancel()
        assertEquals(PlaybackOutcome(null, false), monitor.finish(ZidooResult(2_400_000, 2_400_000, "playback_completion")))
        assertTrue(reporter.events.isEmpty())
    }

    @Test fun discMenuWaitsForTheFeatureAndIgnoresMenuProgress() = runTest {
        val disc = app.zmby.emby.MediaSourceInfo("disc", container = "blurayiso")
        val config = MonitorConfig.forDisc(app.zmby.media.discFormat(disc), bluRayMenu = true)
        assertEquals(180_000L, config.startupTimeoutMs)
        assertEquals(30_000L, MonitorConfig.forDisc(null).startupTimeoutMs)
        val player = FakePlayer().apply { status = playing(900).copy(durationMs = 1_000) }
        val monitor = PlaybackMonitor(player, Recorder(), 0, null, config = config, now = { testScheduler.currentTime }, reportScope = this)
        val job = launch { monitor.watch() }
        advanceTimeBy(181_000)
        assertTrue(player.polls in 100..115)
        assertFalse(monitor.started)
        val menuExit = ZidooResult(900, 1_000, "playback_completion")
        assertEquals(PlaybackOutcome(null, false), monitor.outcome(menuExit))
        player.status = playing(20_000)
        advanceTimeBy(1_100)
        assertTrue(monitor.started)
        player.status = playing(900).copy(durationMs = 1_000)
        advanceTimeBy(1_100)
        assertEquals(PlaybackOutcome(20_000, false), monitor.outcome(menuExit))
        job.cancel()
        monitor.finish(menuExit)
    }

    @Test fun remembersSelectionOnlyAfterConfirmedPlaybackAndOnlyOnce() = runTest {
        var remembered = 0
        val player = FakePlayer().apply { status = playing(1_000) }
        val monitor = PlaybackMonitor(player, Recorder(), 0, 9_000_000, onStarted = { remembered++ }, reportScope = this)
        assertEquals(0, remembered)
        val job = launch { monitor.watch() }
        advanceTimeBy(1_000)
        assertEquals(1, remembered)
        job.cancel()
        monitor.finish(ZidooResult(2_000, 9_000_000, "user"))
        assertEquals(1, remembered)
    }

    @Test fun failedOrUnknownLaunchDoesNotBecomeAPlaybackMemoryButPositiveResultDoes() = runTest {
        var remembered = 0
        fun fresh() = PlaybackMonitor(FakePlayer(), Recorder(), 0, 9_000_000, onStarted = { remembered++ }, reportScope = this)
        fresh().finish(null)
        fresh().finish(ZidooResult(0, null, "playback_error"))
        fresh().finish(ZidooResult(0, null, "user"))
        assertEquals(0, remembered)
        fresh().finish(ZidooResult(5_000, null, "user"))
        assertEquals(1, remembered)
    }

    @Test fun recordsASessionWithPausesAndSkipsAndFinishesIt() = runTest {
        val player = FakePlayer().apply { status = playing(60_000) }
        val sink = SessionSink()
        val monitor = PlaybackMonitor(player, Recorder(), 60_000, 9_000_000, now = { testScheduler.currentTime }, session = sink, reportScope = this)
        val job = launch {
            monitor.watch()
        }
        advanceTimeBy(1)
        assertEquals(listOf("start@60000"), sink.events)
        // Ten seconds of playing, one sample a second.
        repeat(10) { player.status = playing(60_000 + (it + 1) * 1_000L); advanceTimeBy(1_000) }
        // Paused for 30 seconds.
        player.status = player.status!!.copy(playing = false)
        advanceTimeBy(30_000)
        // A seek far ahead, then five more seconds.
        player.status = playing(500_000)
        advanceTimeBy(1_000)
        repeat(5) { player.status = playing(500_000 + (it + 1) * 1_000L); advanceTimeBy(1_000) }
        job.cancel()
        monitor.finish(ZidooResult(505_000, 9_000_000, "user"))
        val last = sink.progress.last()
        assertEquals(15_000L, last.watchedMs)
        assertEquals(2, last.spans.size)
        assertTrue(sink.events.any { it.startsWith("checkpoint") })
        assertEquals("finished@505000 completed=false", sink.events.last())
    }

    @Test fun noSessionWhenThePlayerWasNeverConfirmed() = runTest {
        val sink = SessionSink()
        PlaybackMonitor(FakePlayer(), Recorder(), 0, 9_000_000, session = sink, reportScope = this).finish(ZidooResult(5_000, null, "user"))
        assertTrue(sink.events.isEmpty())
    }

    private class SessionSink : PlaySessionSink {
        val events = mutableListOf<String>()
        val progress = mutableListOf<SessionProgress>()
        override suspend fun started(at: Long, positionMs: Long) { events += "start@$positionMs" }
        override suspend fun checkpoint(progress: SessionProgress) { events += "checkpoint@${progress.positionMs}"; this.progress += progress }
        override suspend fun finished(progress: SessionProgress, positionMs: Long?, runtimeMs: Long?, completed: Boolean) {
            events += "finished@$positionMs completed=$completed"; this.progress += progress
        }
    }

    private class FakePlayer : PlayerStatusSource {
        var status: ZidooStatus? = null
        val seeks = mutableListOf<Long>()
        var polls = 0
        override suspend fun status() = status.also { polls++ }
        override suspend fun seekTo(positionMs: Long): Boolean {
            seeks += positionMs
            status = status?.copy(positionMs = positionMs)
            return true
        }
    }

    private class Recorder : PlaybackReporter {
        val events = mutableListOf<String>()
        override suspend fun start(positionMs: Long) { events += "start@$positionMs" }
        override suspend fun progress(positionMs: Long, paused: Boolean) { events += "progress@$positionMs${if (paused) " paused" else ""}" }
        override suspend fun stopped(positionMs: Long) { events += "stopped@$positionMs" }
        override suspend fun markPlayed() { events += "played" }
    }

    private fun playing(pos: Long, path: String = "a.mkv") = ZidooStatus(true, pos, 9_000_000, path, null)

    private fun TestScope.monitor(player: FakePlayer, reporter: Recorder, start: Long = 0, runtime: Long? = 9_000_000, percent: Int = 90) =
        PlaybackMonitor(player, reporter, start, runtime, percent, now = { testScheduler.currentTime }, reportScope = this)

    @Test fun ignoresOldVideoWhileWaitingForThisAttempt() = runTest {
        val player = FakePlayer().apply { status = playing(80_000, "old.mkv") }
        val reporter = Recorder()
        val monitor = PlaybackMonitor(player, reporter, 123_000, 9_000_000,
            now = { testScheduler.currentTime }, acceptsStatus = { matchesPlaybackPath(it.path, "new.mkv") }, reportScope = this)
        val job = launch { monitor.watch() }
        advanceTimeBy(1_000)
        assertTrue(reporter.events.isEmpty())
        assertTrue(player.seeks.isEmpty())
        player.status = playing(123_000, "new.mkv")
        advanceTimeBy(1_000)
        assertEquals(listOf("start@123000"), reporter.events)
        job.cancel()
        monitor.finish(ZidooResult(null, null, "user"))
        monitor.finish(ZidooResult(null, null, "user"))
        assertEquals(listOf("start@123000", "stopped@123000"), reporter.events)
    }

    @Test fun fixedDanmuStrmNameWaitsForFreshEpisodeStatusBeforeReportingOrSeeking() = runTest {
        val path = "/storage/emulated/0/Movies/zmby_danmu.strm"
        val old = playing(8_999_000, path).copy(playing = false)
        val player = FakePlayer().apply { status = old }
        val reporter = Recorder()
        val monitor = PlaybackMonitor(player, reporter, 5_000, 9_000_000,
            now = { testScheduler.currentTime },
            acceptsStatus = { matchesPlaybackAttempt(it, old, setOf("file://$path")) }, reportScope = this)
        val job = launch { monitor.watch() }
        advanceTimeBy(1_000)
        assertTrue(reporter.events.isEmpty())
        assertTrue(player.seeks.isEmpty())
        player.status = playing(5_000, path)
        advanceTimeBy(1_000)
        assertEquals(listOf("start@5000"), reporter.events)
        assertTrue(player.seeks.isEmpty())
        job.cancel()
        monitor.finish(ZidooResult(5_000, 9_000_000, "user"))
        assertEquals(listOf("start@5000", "stopped@5000"), reporter.events)
    }

    @Test
    fun reportsStartThenProgressEveryTenSeconds() = runTest {
        val player = FakePlayer()
        val reporter = Recorder()
        val m = monitor(player, reporter)
        val job = launch { m.watch() }
        advanceTimeBy(2_000)
        player.status = playing(1_000)
        advanceTimeBy(1_000)
        assertEquals(listOf("start@1000"), reporter.events)

        player.status = playing(11_000)
        advanceTimeBy(10_500)
        assertEquals("progress@11000", reporter.events.last())
        job.cancel()

        m.finish(ZidooResult(positionMs = 12_345, durationMs = null, endBy = "user"))
        assertEquals("stopped@12345", reporter.events.last())
    }

    @Test
    fun seeksWhenThePlayerIgnoredTheRequestedStart() = runTest {
        val player = FakePlayer().apply { status = playing(0) }
        val reporter = Recorder()
        val job = launch { monitor(player, reporter, start = 600_000).watch() }
        advanceTimeBy(100)
        assertEquals(listOf(600_000L), player.seeks)
        assertEquals("start@600000", reporter.events.first())
        job.cancel()
    }

    @Test
    fun skipsTheIntroThroughThePlayerAndReportsTheJump() = runTest {
        val player = FakePlayer().apply { status = playing(58_000) }
        val reporter = Recorder()
        val skipper = kotlinx.coroutines.CompletableDeferred(
            app.zmby.segments.SegmentSkipper(listOf(app.zmby.segments.Segment(app.zmby.segments.SegmentKind.Intro, 60_000, 150_000)), skipIntro = true, skipRecap = true, skipEnd = true),
        )
        val m = PlaybackMonitor(player, reporter, 0, 9_000_000, 90, now = { testScheduler.currentTime }, skipper = skipper, reportScope = this)
        val job = launch { m.watch() }
        advanceTimeBy(1_100)
        player.status = playing(59_000)
        advanceTimeBy(1_000)
        player.status = playing(60_500)
        advanceTimeBy(1_000)
        assertEquals(listOf(150_000L), player.seeks)
        assertEquals("progress@150000", reporter.events.last())
        assertEquals(1, m.skips)
        job.cancel()
    }

    @Test
    fun offersAButtonOnTheOverlayAndReportsTheSeekItMakes() = runTest {
        val player = FakePlayer().apply { status = playing(58_000) }
        val reporter = Recorder()
        val skipper = kotlinx.coroutines.CompletableDeferred(
            app.zmby.segments.SegmentSkipper(
                listOf(app.zmby.segments.Segment(app.zmby.segments.SegmentKind.Intro, 60_000, 150_000)),
                mapOf(app.zmby.segments.SegmentKind.Intro to app.zmby.segments.SkipMode.Button),
            ),
        )
        val seen = mutableListOf<String>()
        val overlay = object : MonitorOverlay {
            override fun onSample(positionMs: Long, durationMs: Long, playing: Boolean) { seen += "sample@$positionMs" }
            override fun onOffer(offer: app.zmby.segments.SkipDecision.Offer): Boolean { seen += "offer@${offer.targetMs}"; return true }
            override fun onSeeked(positionMs: Long) { seen += "seeked@$positionMs" }
        }
        val m = PlaybackMonitor(player, reporter, 0, 9_000_000, 90, now = { testScheduler.currentTime }, skipper = skipper, overlay = overlay, reportScope = this)
        val job = launch { m.watch() }
        advanceTimeBy(1_100)
        player.status = playing(59_000)
        advanceTimeBy(1_000)
        player.status = playing(60_500)
        advanceTimeBy(1_000)
        // Offered, not seeked by the monitor.
        assertTrue(player.seeks.isEmpty())
        assertTrue("offer@150000" in seen)
        // The user pressed OK: the overlay seeks through the monitor; the next poll reports it.
        assertTrue(m.seekFromOverlay(150_000))
        assertEquals(listOf(150_000L), player.seeks)
        player.status = playing(150_200)
        advanceTimeBy(1_000)
        assertTrue("progress@150000" in reporter.events)
        assertEquals(1, m.skips)
        job.cancel()
    }

    @Test
    fun skipsByItselfWhenTheOverlayCannotAsk() = runTest {
        val player = FakePlayer().apply { status = playing(58_000) }
        val reporter = Recorder()
        val skipper = kotlinx.coroutines.CompletableDeferred(
            app.zmby.segments.SegmentSkipper(
                listOf(app.zmby.segments.Segment(app.zmby.segments.SegmentKind.Intro, 60_000, 150_000)),
                mapOf(app.zmby.segments.SegmentKind.Intro to app.zmby.segments.SkipMode.Button),
            ),
        )
        // The permission was revoked while playing: the overlay closed and refuses the offer.
        val closed = object : MonitorOverlay {
            override fun onSample(positionMs: Long, durationMs: Long, playing: Boolean) {}
        }
        val m = PlaybackMonitor(player, reporter, 0, 9_000_000, 90, now = { testScheduler.currentTime }, skipper = skipper, overlay = closed, reportScope = this)
        val job = launch { m.watch() }
        advanceTimeBy(1_100)
        player.status = playing(59_000)
        advanceTimeBy(1_000)
        player.status = playing(60_500)
        advanceTimeBy(1_000)
        assertEquals(listOf(150_000L), player.seeks)
        job.cancel()
    }

    @Test
    fun pauseIsReportedImmediately() = runTest {
        val player = FakePlayer().apply { status = playing(5_000) }
        val reporter = Recorder()
        val job = launch { monitor(player, reporter).watch() }
        advanceTimeBy(1_500)
        player.status = playing(6_000).copy(playing = false)
        advanceTimeBy(1_000)
        assertEquals("progress@6000 paused", reporter.events.last())
        job.cancel()
    }

    @Test
    fun stopsWatchingWhenThePlayerOpensAnotherFile() = runTest {
        val player = FakePlayer().apply { status = playing(5_000) }
        val reporter = Recorder()
        val m = monitor(player, reporter)
        val job = launch { m.watch() }
        advanceTimeBy(1_500)
        player.status = playing(1_000, path = "b.mkv")
        advanceTimeBy(30_000)
        assertTrue(job.isCompleted)
        assertEquals(5_000L, m.lastPositionMs)
    }

    @Test
    fun completionReportsTheFullDuration() = runTest {
        val player = FakePlayer().apply { status = playing(8_990_000) }
        val reporter = Recorder()
        val m = monitor(player, reporter)
        val job = launch { m.watch() }
        advanceTimeBy(500)
        job.cancel()
        m.finish(ZidooResult(positionMs = null, durationMs = 9_001_000, endBy = "playback_completion"))
        assertEquals(listOf("stopped@9001000", "played"), reporter.events.takeLast(2))
    }

    @Test
    fun resultAloneStillReportsWhenTheStatusApiNeverAnswered() = runTest {
        val reporter = Recorder()
        val m = monitor(FakePlayer(), reporter, start = 30_000)
        m.finish(ZidooResult(positionMs = 95_000, durationMs = null, endBy = "user"))
        assertEquals(listOf("start@30000", "stopped@95000"), reporter.events)
    }

    @Test
    fun nothingKnownLeavesTheResumePointAlone() = runTest {
        val reporter = Recorder()
        val m = monitor(FakePlayer(), reporter, start = 30_000)
        m.finish(null)
        m.finish(ZidooResult(1, null, null)) // second call is ignored
        assertEquals(emptyList<String>(), reporter.events)
    }

    @Test
    fun finalPositionRules() {
        assertEquals(9_000_000L, resolveFinalPosition(ZidooResult(null, null, "playback_completion"), 8_000_000, 9_000_000))
        assertEquals(42L, resolveFinalPosition(ZidooResult(42, null, "user"), 10, null))
        assertEquals(10L, resolveFinalPosition(ZidooResult(0, null, "user"), 10, null))
        assertEquals(null, resolveFinalPosition(null, null, 9_000_000))
    }

    @Test
    fun stoppingPastTheThresholdMarksPlayed() = runTest {
        val player = FakePlayer()
        val reporter = Recorder()
        val m = monitor(player, reporter, runtime = 1_000_000, percent = 90)
        val job = launch { m.watch() }
        player.status = playing(950_000)
        advanceTimeBy(2_000)
        job.cancel()
        val outcome = m.finish(ZidooResult(positionMs = 950_000, durationMs = 1_000_000, endBy = "user"))
        assertEquals(PlaybackOutcome(950_000, watched = true), outcome)
        assertEquals(listOf("start@950000", "stopped@950000", "played"), reporter.events)
    }

    @Test
    fun stoppingBeforeTheThresholdOnlyReportsThePosition() = runTest {
        val player = FakePlayer()
        val reporter = Recorder()
        val m = monitor(player, reporter, runtime = 1_000_000, percent = 90)
        val outcome = m.finish(ZidooResult(positionMs = 500_000, durationMs = 1_000_000, endBy = "user"))
        assertEquals(false, outcome?.watched)
        assertTrue("played" !in reporter.events)
    }

    @Test
    fun unscrapedItemUsesThePlayersDuration() = runTest {
        // The server has no runtime yet; the player's duration decides.
        val player = FakePlayer()
        val reporter = Recorder()
        val m = monitor(player, reporter, runtime = null, percent = 90)
        val outcome = m.finish(ZidooResult(positionMs = 590_000, durationMs = 600_000, endBy = "user"))
        assertEquals(true, outcome?.watched)
        assertEquals("played", reporter.events.last())
    }

    @Test
    fun zidooReportsOnlyThePathOfAnHttpStream() {
        // Z9X 8K, real server, direct play: getPlayStatus path for the URL zmby handed over.
        val direct = "https://emby.example.com/videos/12845/original.mkv?DeviceId=d&MediaSourceId=mediasource_12845&PlaySessionId=p&api_key=k"
        assertTrue(matchesPlaybackPath("/videos/12845/original.mkv", direct))
        assertTrue(matchesPlaybackPath(direct, direct))
        assertFalse(matchesPlaybackPath("/videos/999/original.mkv", direct))
        assertFalse(matchesPlaybackPath("/videos/12845/original.mkv", "https://emby.example.com/"))
        // Relay URLs carry a per-session id and may hold an encoded file name.
        val relay = "http://127.0.0.1:41234/r/abc123/%E6%97%A0%E7%91%95%E4%BF%AE%E5%A5%B3.mkv"
        assertTrue(matchesPlaybackPath("/r/abc123/%E6%97%A0%E7%91%95%E4%BF%AE%E5%A5%B3.mkv", relay))
        assertTrue(matchesPlaybackPath("/r/abc123/无瑕修女.mkv", relay))
        assertFalse(matchesPlaybackPath("/r/old999/无瑕修女.mkv", relay))
        // Local STRM files keep the file rule; a bare path never matches a non-http URI.
        assertTrue(matchesPlaybackPath("/storage/emulated/0/zmby/a.strm", "file:///storage/emulated/0/zmby/a.strm"))
        assertFalse(matchesPlaybackPath("/a.strm", "content://x/a.strm"))
    }
}
