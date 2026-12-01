package app.zmby.ui

import app.zmby.catalog.CatalogSeason
import app.zmby.ui.screens.DetailDisplay
import app.zmby.ui.screens.SeriesShape
import app.zmby.ui.screens.seriesHeading
import app.zmby.emby.BaseItemDto
import app.zmby.emby.UserItemData
import app.zmby.ui.screens.currentEpisode
import app.zmby.ui.screens.seriesPlayLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The series page's main button follows the episode focus is on (ui-spec §2.3). */
class SeriesHeaderTest {
    private fun ep(n: Int, positionTicks: Long = 0) =
        BaseItemDto(id = "e$n", name = "第 $n 集", type = "Episode", userData = UserItemData(playbackPositionTicks = positionTicks))

    private val season = (1..10).map { ep(it) }

    private val series = DetailDisplay("长夜", "全剧故事", listOf("剧情"), 2018, null, 8.0, true, "series-art", null)

    @Test fun `expanded heading and compact metadata follow the season in either direction`() {
        val first = CatalogSeason(1, "第一季", 8, "2018-10-01", "第一季故事")
        val second = CatalogSeason(2, "第二季", 6, "2022-09-01", "第二季故事", 9.0)
        val shape = SeriesShape(seasons = listOf(first, second), season = 1, selectedSeason = first)
        val opening = seriesHeading(series, shape, false)
        assertEquals("长夜 · 第一季", opening.display.title)
        assertEquals("2018 · 8 集 · 剧情", opening.meta)
        val next = seriesHeading(series, shape.copy(season = 2, selectedSeason = second), false,
            artwork = series.copy(logo = "season-logo", backdrop = "season-art"))
        assertEquals("season-art", next.display.backdrop)
        assertEquals("season-logo", next.display.logo)
        assertEquals("第二季 · 2022 · 6 集 · 剧情 · 本季评分 9.0", next.meta)
        assertEquals("第二季故事", next.display.overview)
        assertEquals("第一季故事", seriesHeading(series, shape, false).display.overview)
    }

    @Test fun `specials with missing fields and unclassified entries cannot inherit the previous season`() {
        val shape = SeriesShape(season = 0, selectedSeason = CatalogSeason(0, "", 0), episodeCount = 2)
        val specials = seriesHeading(series, shape, false)
        assertEquals("长夜 · 特别篇", specials.display.title)
        assertEquals("2 集 · 剧情", specials.meta)
        assertEquals("全剧简介 · 全剧故事", specials.display.overview)
        assertNull(specials.display.year)
        assertEquals(2023, seriesHeading(series, shape.copy(firstEpisodeYear = 2023), false).display.year)
        val unclassified = seriesHeading(series, shape, true)
        assertEquals(series, unclassified.display)
        assertEquals("未归类 · 2018 · 剧情", unclassified.meta)
    }

    @Test fun `the focused episode wins over the anchor`() {
        assertEquals("e8", currentEpisode(season, "e8", anchor = ep(7))?.id)
    }

    @Test fun `without focus the anchor, else the first episode`() {
        assertEquals("e7", currentEpisode(season, null, anchor = ep(7))?.id)
        assertEquals("e1", currentEpisode(season, null, anchor = null)?.id)
        // The anchor is in another season.
        assertEquals("e1", currentEpisode(season, null, anchor = ep(42))?.id)
    }

    @Test fun `an episode of another season is not current any more`() {
        assertEquals("e7", currentEpisode(season, "s2e3", anchor = ep(7))?.id)
        assertNull(currentEpisode(emptyList(), "e8", anchor = ep(7)))
    }

    @Test fun `the current episode comes from the reloaded list, with its new progress`() {
        val reloaded = season.map { if (it.id == "e8") ep(8, positionTicks = 6_000_000_000) else it }
        assertEquals(6_000_000_000, currentEpisode(reloaded, "e8", anchor = null)?.userData?.playbackPositionTicks)
    }

    @Test fun `label for resuming and for starting`() {
        assertEquals("继续 S1 E7 · 剩余 12 分钟", seriesPlayLabel("S1 E7", 600_000, "剩余 12 分钟"))
        assertEquals("播放 S1 E8", seriesPlayLabel("S1 E8", 0, "剩余 45 分钟"))
        assertEquals("播放", seriesPlayLabel(null, 0, null))
        assertEquals("继续", seriesPlayLabel(null, 1, null))
    }
}
