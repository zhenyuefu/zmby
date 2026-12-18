package app.zmby.segments

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.zmby.data.ProviderState
import app.zmby.data.SegmentProvider
import app.zmby.emby.BaseItemDto
import app.zmby.emby.ChapterInfo
import app.zmby.emby.msToTicks
import app.zmby.store.ZmbyDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SegmentRepositoryTest {
    private lateinit var db: ZmbyDatabase
    private var now = 1_000_000L

    private class FakeClient(override val provider: SegmentProvider, var answer: ProviderAnswer) : SegmentClient {
        var calls = 0
        override suspend fun fetch(query: SegmentQuery, key: String?): ProviderAnswer { calls++; return answer }
    }

    private val tidb = FakeClient(SegmentProvider.TheIntroDB, ProviderAnswer.Found(ProviderSegments(listOf(Segment(SegmentKind.Intro, 60_000, 150_000), Segment(SegmentKind.Credits, 2_500_000, null)))))
    private val idb = FakeClient(SegmentProvider.IntroDB, ProviderAnswer.Empty)
    private var order = listOf(SegmentProvider.Local, SegmentProvider.Emby, SegmentProvider.TheIntroDB, SegmentProvider.IntroDB)

    private val repo by lazy {
        SegmentRepository(db.sources(), listOf(tidb, idb), { order.mapIndexed { i, p -> ProviderState(p, true, i) } }, { null }) { now }
    }
    private val series = BaseItemDto(id = "s", type = "Series", providerIds = mapOf("Tmdb" to "1"))
    private val ep = BaseItemDto(id = "e", type = "Episode", seriesId = "s", parentIndexNumber = 1, indexNumber = 2)
    private val key = "series:tmdb:1:s01:e02"

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), ZmbyDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun close() = db.close()

    @Test fun `phone editing season leaves this episode override intact`() = runBlocking {
        repo.saveManual(key, ManualMarks(introEndMs = 45_000))
        val season = requireNotNull(SegmentRepository.seasonKey(key))
        repo.saveManual(season, ManualMarks(introEndMs = 60_000, creditsStartMs = 2_100_000))
        val saved = repo.manual(key)
        assertEquals(45_000L, saved.episode.inheriting(saved.season).introEndMs)
        assertEquals(2_100_000L, saved.episode.inheriting(saved.season).creditsStartMs)
        assertEquals(60_000L, saved.season.introEndMs)
    }

    @Test fun `providers answer once and are cached, nothing-there for a day`() = runBlocking {
        val plan = repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(SegmentProvider.TheIntroDB, plan[SegmentKind.Intro]?.first)
        repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(1, tidb.calls); assertEquals(1, idb.calls)
        now += SegmentRules.EMPTY_TTL_MS
        repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(1, tidb.calls); assertEquals(2, idb.calls)
    }

    @Test fun `local marks for the season apply, the episode's own win, and come first`() = runBlocking {
        repo.saveManual(key, ManualMarks(introEndMs = 80_000, season = true))
        assertEquals(SavedMarks(ManualMarks(), ManualMarks(introEndMs = 80_000, season = true)), repo.manual(key))
        assertEquals(ManualMarks(introEndMs = 80_000, season = true), repo.manual("series:tmdb:1:s01:e03").season)
        var plan = repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(SegmentProvider.Local to Segment(SegmentKind.Intro, 0, 80_000), plan[SegmentKind.Intro])
        assertEquals(SegmentProvider.TheIntroDB, plan[SegmentKind.Credits]?.first)
        repo.saveManual(key, ManualMarks(introEndMs = 70_000, creditsStartMs = 2_400_000))
        assertEquals(ManualMarks(70_000, 2_400_000, season = false), repo.manual(key).episode)
        plan = repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(Segment(SegmentKind.Intro, 0, 70_000), plan[SegmentKind.Intro]?.second)
        assertEquals(Segment(SegmentKind.Credits, 2_400_000, null), plan[SegmentKind.Credits]?.second)
    }

    @Test fun `a kind the episode has no mark of falls back to the season's`() = runBlocking {
        repo.saveManual(key, ManualMarks(introEndMs = 70_000))
        repo.saveManual("series:tmdb:1:s01:e03", ManualMarks(creditsStartMs = 2_400_000, season = true))
        assertEquals(SavedMarks(ManualMarks(introEndMs = 70_000), ManualMarks(creditsStartMs = 2_400_000, season = true)), repo.manual(key))
        val plan = repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(SegmentProvider.Local to Segment(SegmentKind.Intro, 0, 70_000), plan[SegmentKind.Intro])
        assertEquals(SegmentProvider.Local to Segment(SegmentKind.Credits, 2_400_000, null), plan[SegmentKind.Credits])
        // Saving the season from this episode clears its own marks: the season's apply to both kinds.
        repo.saveManual(key, ManualMarks(introEndMs = 85_000, creditsStartMs = 2_400_000, season = true))
        assertEquals(ManualMarks(), repo.manual(key).episode)
        assertEquals(Segment(SegmentKind.Intro, 0, 85_000), repo.plan(ep, series, key, 2_700_000) { emptyList() }[SegmentKind.Intro]?.second)
    }

    @Test fun `Emby markers, borrowed within tolerance, and unkeyed items never go out`() = runBlocking {
        order = listOf(SegmentProvider.Emby, SegmentProvider.TheIntroDB)
        val other = BaseItemDto(id = "o", runTimeTicks = msToTicks(2_701_000), chapters = listOf(ChapterInfo(null, msToTicks(95_000), "IntroEnd")))
        val plan = repo.plan(ep, series, key, 2_700_000) { listOf(other) }
        assertEquals(SegmentProvider.Emby to Segment(SegmentKind.Intro, 0, 95_000), plan[SegmentKind.Intro])
        val unkeyed = repo.plan(ep, null, "item:a:e", 2_700_000) { emptyList() }
        assertTrue(unkeyed.isEmpty())
        assertEquals(1, tidb.calls)
    }

    @Test fun `Emby markers follow the version played, not the item's default cut`() = runBlocking {
        order = listOf(SegmentProvider.Emby, SegmentProvider.TheIntroDB)
        // The item's chapters are the 45-minute cut's; an extended 55-minute cut is played.
        val item = ep.copy(runTimeTicks = msToTicks(2_700_000), chapters = listOf(ChapterInfo(null, msToTicks(95_000), "IntroEnd")))
        val extended = BaseItemDto(id = "e2", runTimeTicks = msToTicks(3_300_000), chapters = listOf(ChapterInfo(null, msToTicks(120_000), "IntroEnd")))
        assertEquals(SegmentProvider.Emby to Segment(SegmentKind.Intro, 0, 95_000), repo.plan(item, series, key, 2_700_000) { listOf(extended) }[SegmentKind.Intro])
        assertEquals(SegmentProvider.Emby to Segment(SegmentKind.Intro, 0, 120_000), repo.plan(item, series, key, 3_300_000) { listOf(extended) }[SegmentKind.Intro])
        // Nothing timed on that cut: the next provider gives the intro.
        assertEquals(SegmentProvider.TheIntroDB, repo.plan(item, series, key, 3_300_000) { emptyList() }[SegmentKind.Intro]?.first)
    }

    @Test fun `a failing provider is paused and its old answer still used`() = runBlocking {
        repo.plan(ep, series, key, 2_700_000) { emptyList() }
        now += SegmentRules.FOUND_TTL_MS
        tidb.answer = ProviderAnswer.Failed("rate limited", 60_000)
        assertEquals(SegmentProvider.TheIntroDB, repo.plan(ep, series, key, 2_700_000) { emptyList() }[SegmentKind.Intro]?.first)
        repo.plan(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(2, tidb.calls)
    }

    @Test fun `saved sources mix full ranges by kind and fall back only for a missing kind`() = runBlocking {
        val recap = Segment(SegmentKind.Recap, 9_000, 39_000)
        val intro = Segment(SegmentKind.Intro, 65_000, 155_000)
        idb.answer = ProviderAnswer.Found(ProviderSegments(listOf(recap, intro), 2_700_000))
        val chapter = ep.copy(chapters = listOf(ChapterInfo(null, msToTicks(2_450_000), "CreditsStart")))
        val marks = ManualMarks(season = true)
            .withSource(SegmentKind.Intro, SegmentProvider.IntroDB)
            .withSource(SegmentKind.Recap, SegmentProvider.IntroDB)
            .withSource(SegmentKind.Credits, SegmentProvider.TheIntroDB)
        repo.saveManual(key, marks)
        val sibling = "series:tmdb:1:s01:e03"
        assertEquals(marks, repo.manual(sibling).season)
        val plan = repo.plan(chapter, series, key, 2_700_000) { emptyList() }
        assertEquals(SegmentProvider.IntroDB to intro, plan[SegmentKind.Intro])
        assertEquals(SegmentProvider.IntroDB to recap, plan[SegmentKind.Recap])
        assertEquals(SegmentProvider.TheIntroDB, plan[SegmentKind.Credits]?.first)
        val longer = repo.plan(chapter, series, key, 2_800_000) { emptyList() }
        assertEquals(SegmentProvider.TheIntroDB, longer[SegmentKind.Intro]?.first)
        assertEquals(null, longer[SegmentKind.Recap])
        repo.saveManual(key, ManualMarks(introEndMs = 75_000))
        val own = repo.plan(chapter, series, key, 2_700_000) { emptyList() }
        assertEquals(SegmentProvider.Local, own[SegmentKind.Intro]?.first)
        assertEquals(SegmentProvider.IntroDB to recap, own[SegmentKind.Recap])
        order = order - SegmentProvider.IntroDB
        val disabled = repo.plan(chapter, series, key, 2_700_000) { emptyList() }
        assertEquals(null, disabled[SegmentKind.Recap])
        assertEquals(plan[SegmentKind.Credits], disabled[SegmentKind.Credits])
        repo.saveManual(key, ManualMarks(season = true))
        assertEquals(SavedMarks(), repo.manual(key))
        assertEquals(SegmentProvider.Emby, repo.plan(chapter, series, key, 2_700_000) { emptyList() }[SegmentKind.Credits]?.first)
    }

    @Test fun `the last stop is kept for the marks editor`() = runBlocking {
        repo.recordStop(key, 1_234_000)
        assertEquals(1_234_000L, repo.lastStop(key))
        assertTrue(repo.plan(ep, series, key, 2_700_000) { emptyList() }.values.none { it.first == SegmentProvider.Local })
    }

    @Test fun `lookup exposes server times even when local marks win and preserves failure status with cache`() = runBlocking {
        repo.saveManual(key, ManualMarks(introEndMs = 80_000))
        var result = repo.lookup(ep, series, key, 2_700_000) { emptyList() }
        assertEquals(SegmentProvider.Local, result.plan[SegmentKind.Intro]?.first)
        assertEquals(150_000L, result.answers[SegmentProvider.TheIntroDB]?.first()?.endMs)
        assertTrue(result.unavailable.isEmpty())
        now += SegmentRules.FOUND_TTL_MS
        tidb.answer = ProviderAnswer.Failed("offline")
        result = repo.lookup(ep, series, key, 2_700_000) { emptyList() }
        assertTrue(SegmentProvider.TheIntroDB in result.unavailable)
        assertTrue(result.answers[SegmentProvider.TheIntroDB]!!.isNotEmpty())
        assertTrue(SegmentProvider.TheIntroDB in repo.lookup(ep, series, key, 2_700_000) { emptyList() }.unavailable)
        tidb.answer = ProviderAnswer.Empty
        repo.retryUnavailable()
        assertTrue(repo.lookup(ep, series, key, 2_700_000) { emptyList() }.unavailable.isEmpty())
    }
}
