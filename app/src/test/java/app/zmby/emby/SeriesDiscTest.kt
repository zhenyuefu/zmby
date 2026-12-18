package app.zmby.emby

import org.junit.Assert.*
import org.junit.Test

class SeriesDiscTest {
    private val item = BaseItemDto("image", type = "Episode", seriesName = "Test", parentIndexNumber = 1, indexNumber = 7)

    @Test fun seasonAndDiscNeedNoEpisodeMetadata() {
        for (path in listOf("s2 disk1.iso", "https://example.org/S2%20disk1.iso?x=Disk2", "Name 2024.S02.Disc.001.iso.strm", "S02D01.iso",
            "C:\\Show\\Season 2\\Disk 1\\BDMV\\index.bdmv", "/show/S02/Disc 1/BDMV")) {
            assertEquals(path, SeriesDisc(2, 1), item.copy(path = path).seriesDisc)
        }
        assertEquals(SeriesDisc(1, 2), item.copy(name = "Disc 2").seriesDisc)
        val bare = item.copy(name = "s2 disk2", parentIndexNumber = null, indexNumber = null)
        assertEquals("Test S2 D2", bare.displayTitle)
        assertEquals(SeriesDisc(2, 2), item.withEpisodeNumbersFrom(bare).seriesDisc)
        assertNull(item.withEpisodeNumbersFrom(bare).indexNumber)
    }

    @Test fun explicitEpisodesOrdinaryVideoAndNonSeriesStayOutOfDiscMode() {
        val disc = item.copy(path = "S01 Disk2.iso")
        for (other in listOf(disc.copy(type = "Movie"), disc.copy(locationType = "Virtual"),
            disc.copy(indexNumberEnd = 9), item.copy(path = "S01E02 Disc 1.iso"),
            item.copy(path = "/tv/show.iso?name=S1.Disk1.iso"), item.copy(name = "D1"),
            item.copy(name = "Disk 0"), item.copy(path = "Disk 1.iso", parentIndexNumber = null),
            item.copy(name = "S01 Disk1", path = "S01 Disk1.mkv"),
            disc.copy(mediaSources = listOf(MediaSourceInfo("dvd", isoType = "Dvd"))))) {
            assertNull(other.toString(), other.seriesDisc)
        }
    }

    @Test fun mergedImagesKeepTheirOwnSourceThroughDetailRefresh() {
        val sources = listOf("S1 Disk1", "S1 Disk2").map { MediaSourceInfo(it, path = "$it.iso") }
        val merged = item.copy(path = sources.first().path, mediaSources = sources)
        val rows = merged.discEntries()
        assertEquals(listOf("s1:d1", "s1:d2"), rows.map { it.seriesDisc?.key })
        val second = merged.withEpisodeNumbersFrom(rows.last())
        assertEquals(SeriesDisc(1, 2), second.seriesDisc)
        assertEquals(sources.takeLast(1), second.sourcesForDisc(sources))
        assertTrue(second.sourcesForDisc(sources.take(1)).isEmpty())
    }
}
