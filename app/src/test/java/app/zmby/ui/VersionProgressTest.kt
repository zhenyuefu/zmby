package app.zmby.ui

import app.zmby.data.ServerConfig
import app.zmby.data.ServerLine
import app.zmby.data.ServerStatus
import app.zmby.data.newestProgress
import app.zmby.emby.BaseItemDto
import app.zmby.emby.MediaSourceInfo
import app.zmby.emby.UserItemData
import app.zmby.emby.msToTicks
import app.zmby.playback.DiscEpisode
import app.zmby.playback.DiscProgress
import app.zmby.ui.screens.EpisodeRow
import app.zmby.ui.screens.withDiscProgress
import app.zmby.playback.PlaybackSelection
import app.zmby.playback.SavedPlayback
import app.zmby.playback.TrackChoice
import app.zmby.ui.screens.Version
import app.zmby.ui.screens.EpisodeSelection
import app.zmby.ui.screens.EpisodeView
import app.zmby.ui.screens.VersionProgress
import app.zmby.ui.screens.VersionsState
import app.zmby.ui.screens.playbackDefault
import org.junit.Assert.assertEquals
import org.junit.Test

class VersionProgressTest {
    private fun server(id: String, order: Int) = ServerStatus(ServerConfig(id, id, listOf(ServerLine("l", "主线路", "http://$id")), "l", "u", "t"), order)
    private val runtime = msToTicks(120 * 60_000L)

    @Test fun confirmedVersionsResumeAtNewestActivityOnTheirOwnServer() {
        val old = version("a", "a1", minutes = 90, at = "2026-11-01T20:00:00Z")
        val latest = version("b", "b1", minutes = 12, at = "2026-11-02T20:00:00Z")
        val uncertain = version("c", "c1", minutes = 80, at = "2026-11-03T20:00:00Z")
        val groups = listOf(old, latest, uncertain).map { v ->
            app.zmby.ui.screens.VersionGroup(v.server, listOf(v), "", possible = v == uncertain)
        }
        val versions = app.zmby.ui.screens.VersionsState(groups, 0, old, ordered = groups.flatMap { it.versions })
        val order = mapOf("a" to 0, "b" to 1, "c" to 2)
        val result = app.zmby.ui.screens.sharedVersionProgress(versions, emptyList(), emptyMap(), order, null, 90)
        assertEquals(latest.item.resumeMs, result.of(old).item.resumeMs)
        assertEquals(old.ref.key, result.of(old).ref.key)
        assertEquals(uncertain.item.resumeMs, result.of(uncertain).item.resumeMs)
        val finished = version("b", "b1", played = true, at = "2026-11-04T20:00:00Z")
        val after = app.zmby.ui.screens.sharedVersionProgress(versions, listOf(finished.ref), emptyMap(), order, null, 90)
        assertEquals(0L, after.of(old).item.resumeMs)
        assertEquals(true, after.of(old).item.userData?.played)
    }

    private fun version(server: String, item: String, source: String = "$item-s", minutes: Long = 0, played: Boolean = false, at: String? = null) =
        Version(server(server, 0), BaseItemDto(id = item, name = "沙丘2", type = "Movie", runTimeTicks = runtime,
            userData = UserItemData(playbackPositionTicks = msToTicks(minutes * 60_000), played = played, lastPlayedDate = at)), MediaSourceInfo(source))

    @Test fun discAndEpisodeNeverExchangeResumeOrFallback() {
        val a = version("a", "single", minutes = 12)
        val b = version("b", "disc", played = true, at = "2026-11-04T20:00:00Z")
        val single = a.copy(item = a.item.copy(type = "Episode", indexNumber = 9))
        val disc = b.copy(item = b.item.copy(type = "Episode", indexNumber = 8, indexNumberEnd = 13))
        val ordered = listOf(single, disc)
        val groups = ordered.map { app.zmby.ui.screens.VersionGroup(it.server, listOf(it), "") }
        val state = VersionsState(groups, 0, single, ordered = ordered)
        val merged = app.zmby.ui.screens.sharedVersionProgress(state, emptyList(), emptyMap(), mapOf("a" to 0, "b" to 1), null, 90)
        assertEquals(single.item.resumeMs, merged.of(single).item.resumeMs)
        assertEquals(true, merged.of(disc).item.userData?.played)
        assertEquals(0, state.alternatesTo(single).size)
        assertEquals(0, state.alternatesTo(disc).size)
    }

    @Test fun fiveEpisodeIsoShowsOnlyTheSelectedClipEvenWhenEmbyMarksThePhysicalItemPlayed() {
        val source = MediaSourceInfo("iso", container = "iso")
        val physical = BaseItemDto("disc", type = "Episode", parentIndexNumber = 1, indexNumber = 1, indexNumberEnd = 5,
            mediaSources = listOf(source), userData = UserItemData(played = true), runTimeTicks = runtime)
        val listing = physical.copy(seriesId = "series", seriesName = "mock")
        val itemFromDetail = physical.copy(indexNumberEnd = null).withEpisodeNumbersFrom(listing)
        assertEquals("series", itemFromDetail.seriesId)
        assertEquals(5, itemFromDetail.rangeEnd)
        val disc = Version(server("a", 0), itemFromDetail, source)
        val single = version("b", "independent")
        val versions = listOf(single, disc)
        val state = VersionsState(versions.map { app.zmby.ui.screens.VersionGroup(it.server, listOf(it), "") }, 0, single, ordered = versions)
        val key = requireNotNull(DiscEpisode.of("a", physical, 3))
        val record = DiscProgress(key, source.id, "series", "mock", 2_700_000L, 1_620_000L, false, 100)
        val records = mapOf(key to record)
        for (n in 1..5) {
            val row = EpisodeRow("s1:e$n", physical.copy(indexNumber = n, indexNumberEnd = null, userData = null),
                null, resources = listOf(disc.ref)).withDiscProgress(records)
            val merged = app.zmby.ui.screens.sharedVersionProgress(state, emptyList(), emptyMap(), mapOf("a" to 0, "b" to 1),
                null, 90, episode = n, discRecords = records)
            val item = merged.of(disc).item
            assertEquals(if (n == 3) 1_620_000L else 0L, item.resumeMs)
            assertEquals(item.resumeMs, row.item.resumeMs)
            assertEquals(false, item.userData?.played == true)
            assertEquals(0L, merged.of(single).item.resumeMs)
            assertEquals(5, item.rangeEnd)
            if (n == 3) {
                assertEquals(disc.key, merged.default?.key)
                assertEquals("继续 S1 E3 · 剩余 18 分钟",
                    app.zmby.ui.screens.seriesActionLabel(row.item, item, app.zmby.media.DiscFormat.Iso, item.resumeMs))
            }
        }
    }

    @Test fun previewOnlyChangesTheSummaryUntilAVersionIsPicked() {
        val selected = version("a", "film", "same-source-id")
        val preview = version("b", "film", "same-source-id")
        val view = EpisodeView(null, VersionsState(emptyList(), 0, selected),
            VersionProgress(listOf(selected, preview), selected))
        val selection = EpisodeSelection()
        selection.preview(null, preview)
        assertEquals(preview, selection.summaryVersion(view, selected))
        assertEquals(selected, selection.selected(view))
        selection.preview(null, null)
        assertEquals(selected, selection.summaryVersion(view, selected))
        selection.pick(null, preview)
        assertEquals(preview, selection.selected(view))
    }

    private fun memory(v: Version, at: String) =
        SavedPlayback(v.server.id, v.item.id, PlaybackSelection.capture(v.source, TrackChoice())!!, java.time.Instant.parse(at).toEpochMilli())

    @Test fun `the copy holding the newest resume point plays, not the ranked first`() {
        val best = version("a", "a1")
        val resumed = version("b", "b1", minutes = 40, at = "2026-11-01T20:00:00Z")
        assertEquals(resumed, playbackDefault(listOf(best, resumed), null, 90))
        // Another source of the same copy ranks first: that one, not just any.
        val remux = version("b", "b1", source = "b1-remux", minutes = 40, at = "2026-11-01T20:00:00Z")
        assertEquals(remux, playbackDefault(listOf(best, remux, resumed), null, 90))
    }

    @Test fun `a newer finish elsewhere means nothing to resume`() {
        val resumed = version("a", "a1", minutes = 40, at = "2026-11-01T20:00:00Z")
        val finished = version("b", "b1", played = true, at = "2026-11-02T20:00:00Z")
        assertEquals(resumed, playbackDefault(listOf(resumed, finished), null, 90))
        val best = version("c", "c1")
        assertEquals(best, playbackDefault(listOf(best, resumed, finished), null, 90))
    }

    @Test fun `the last start here wins when it is that copy or came later`() {
        val best = version("a", "a1")
        val resumed = version("b", "b1", minutes = 40, at = "2026-11-01T20:00:00Z")
        val other = version("c", "c1")
        assertEquals(other, playbackDefault(listOf(best, resumed, other), memory(other, "2026-11-02T08:00:00Z"), 90))
        assertEquals(resumed, playbackDefault(listOf(best, resumed, other), memory(other, "2026-10-30T08:00:00Z"), 90))
        // The remembered source of the resumed copy, not the ranked one.
        val remux = version("b", "b1", source = "b1-remux", minutes = 40, at = "2026-11-01T20:00:00Z")
        assertEquals(resumed, playbackDefault(listOf(best, remux, resumed), memory(resumed, "2026-10-30T08:00:00Z"), 90))
    }

    @Test fun `a resume point past the watch threshold is not one`() {
        val best = version("a", "a1")
        val almost = version("b", "b1", minutes = 115, at = "2026-11-01T20:00:00Z")
        assertEquals(best, playbackDefault(listOf(best, almost), null, 90))
        assertEquals(null, playbackDefault(emptyList(), null, 90))
    }

    @Test fun `stored and reported progress merge by last played time`() {
        val old = UserItemData(playbackPositionTicks = 10, lastPlayedDate = "2026-11-01T08:00:00Z")
        val new = UserItemData(playbackPositionTicks = 20, lastPlayedDate = "2026-11-02T08:00:00Z")
        val untimed = UserItemData(playbackPositionTicks = 30)
        assertEquals(mapOf("a:1" to new, "b:2" to old), newestProgress(mapOf("a:1" to old, "b:2" to old), mapOf("a:1" to new)))
        assertEquals(mapOf("a:1" to new), newestProgress(mapOf("a:1" to new), mapOf("a:1" to old)))
        assertEquals(mapOf("a:1" to old), newestProgress(mapOf("a:1" to untimed), mapOf("a:1" to old)))
        assertEquals(mapOf("a:1" to old), newestProgress(mapOf("a:1" to old), mapOf("a:1" to untimed)))
    }

    @Test fun `next episode remembers high bitrate 1080p on its own series and server`() {
        fun ep(id: String, width: Int, rate: Long, server: String = "a"): Version {
            val v = version(server, "e8", id)
            return v.copy(item = v.item.copy(type = "Episode", seriesId = "show"),
                source = v.source.copy(bitrate = rate, mediaStreams = listOf(app.zmby.emby.MediaStream(0, "Video", width = width, height = width * 9 / 16))))
        }
        val high = ep("BD", 1920, 32_000_000)
        val ranked = listOf(ep("4k", 3840, 8_000_000), ep("wrongServer", 1920, 32_000_000, "b"), ep("web", 1920, 5_000_000), high)
        val previous = memory(high, "2026-11-01T00:00:00Z").copy(itemId = "e7", seriesId = "show", edition = app.zmby.playback.EpisodeEdition.of(high.source))
        assertEquals(high, playbackDefault(ranked, null, 90, previous))
        assertEquals(ranked.first(), playbackDefault(ranked, null, 90, previous.copy(seriesId = "another")))
    }
}
