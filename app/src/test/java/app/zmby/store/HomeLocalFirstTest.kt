package app.zmby.store

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.zmby.SessionStore
import app.zmby.aggregate.FanOut
import app.zmby.aggregate.HomeFeed
import app.zmby.aggregate.HomeWatchingPreview
import app.zmby.aggregate.WatchAccount
import app.zmby.aggregate.HomeServers
import app.zmby.aggregate.WatchingFeed
import app.zmby.data.Library
import app.zmby.data.MemoryCapsStore
import app.zmby.data.MemoryRegistryStore
import app.zmby.data.ServerConfig
import app.zmby.data.ServerLine
import app.zmby.data.ServerRegistry
import app.zmby.emby.ClientInfo
import app.zmby.emby.EmbyClient
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 先本地、后刷新 for the home rows (local-data spec) against a fake Emby: rows come from the store,
 * 最新添加 is not asked again within ten minutes, and a server that is gone leaves its rows in place.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class HomeLocalFirstTest {
    private val server = MockWebServer()
    private val hits = ConcurrentHashMap<String, AtomicInteger>()
    private lateinit var db: ZmbyDatabase
    @Volatile private var latestStatus = 200
    @Volatile private var browseStatus = 200
    private lateinit var registry: ServerRegistry
    private lateinit var library: Library
    private var now = 10_000_000L

    private fun count(path: String) = hits[path]?.get() ?: 0

    @Test fun concurrentHomeRefreshAndProcessRestartShareFreshViews() = runBlocking {
        now = System.currentTimeMillis()
        val (home, servers) = feed()
        kotlinx.coroutines.coroutineScope {
            launch { home.refresh(servers, now = now) }
            launch { home.refreshServer("s1", now = now) }
        }
        val (restarted, _) = feed()
        restarted.refreshServer("s1", now = now)
        assertEquals(1, count("views"))
        assertEquals(1, count("latest"))
        restarted.refreshServer("s1", force = true, now = now)
        assertEquals(2, count("views"))
    }

    @Test fun optionalRowFailuresBackOffAndManualRefreshBypasses() = runBlocking {
        val (home, servers) = feed()
        browseStatus = 500
        repeat(3) { home.refresh(servers, now = now) }
        assertEquals(1, count("recent"))
        assertEquals(false, registry.isCooling("s1"))
        home.refresh(servers, force = true, now = now)
        assertEquals(2, count("recent"))
        browseStatus = 200
        home.refresh(servers, now = now + 61_000)
        assertEquals(3, count("recent"))
        assertEquals("m1", home.rows(servers).first().latest.single().item.id)
    }

    @Test fun localStopIsInFirstWatchingEmissionWithoutServerLists() = runBlocking {
        val (home, servers) = feed()
        val store = LocalStore(db, kotlinx.serialization.json.Json { ignoreUnknownKeys = true }) { now }
        val movie = app.zmby.emby.BaseItemDto(id = "film", type = "Movie", providerIds = mapOf("Tmdb" to "12"))
        val ref = app.zmby.data.ServerItem("s1", movie)
        val progress = app.zmby.emby.UserItemData(playbackPositionTicks = 123_000_000, lastPlayedDate = "2026-12-01T00:00:00Z")
        val at = java.time.Instant.parse(progress.lastPlayedDate).toEpochMilli()
        store.recordStop(ref, progress, at)
        val card = home.rows(servers).first().watching.single()
        assertEquals(12_300L, card.startMs)
        assertEquals(ref.key, card.target?.key)
        assertEquals(0, server.requestCount)
        store.recordStop(ref, progress.copy(played = true, playbackPositionTicks = 0), at + 1)
        assertEquals(emptyList<app.zmby.aggregate.WatchCard>(), home.rows(servers).first().watching)
    }

    @Test fun cachedParentsMergeLocalStopsAndPreviewSurvivesRestartWithinAccountScope() = runBlocking {
        val (home, _) = feed()
        val store = LocalStore(db, kotlinx.serialization.json.Json { ignoreUnknownKeys = true }) { now }
        val accounts = listOf(WatchAccount("s1", "u1", "one"), WatchAccount("s2", "u2", "two"))
        accounts.forEachIndexed { index, account ->
            val parent = app.zmby.emby.BaseItemDto(id = "p$index", type = "Series", providerIds = mapOf("Tmdb" to "42"))
            val ep = app.zmby.emby.BaseItemDto(id = "e$index", type = "Episode", seriesId = parent.id, parentIndexNumber = 1, indexNumber = index + 1)
            store.putItems(account.server, listOf(parent))
            store.recordStop(app.zmby.data.ServerItem(account.server, ep), app.zmby.emby.UserItemData(playbackPositionTicks = 100_000L), now + index)
        }
        val cards = home.watching.cards(accounts.map { it.server }, mapOf("s1" to 0, "s2" to 1)).first()
        assertEquals("s2:e1", cards.single().target?.key)
        val preview = HomeWatchingPreview(accounts, true, cards)
        preview.save(db.repoCache())
        assertEquals(preview, HomeWatchingPreview.read(db.repoCache(), accounts, true))
        assertEquals(null, HomeWatchingPreview.read(db.repoCache(), accounts.reversed(), true))
        assertEquals(null, HomeWatchingPreview.read(db.repoCache(), accounts, false))
        val changed = listOf(accounts.first().copy(user = "other"), accounts.last())
        assertEquals(null, HomeWatchingPreview.read(db.repoCache(), changed, true))
        store.deleteServer("s1")
        assertEquals(null, HomeWatchingPreview.read(db.repoCache(), accounts, true))
        assertEquals(0, server.requestCount)
    }

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val kind = when {
                    path.endsWith("/Views") -> "views"
                    path.endsWith("/Items/Resume") -> "resume"
                    path.endsWith("/Items/Latest") -> "latest"
                    path.endsWith("/Items") && request.requestUrl!!.queryParameter("SortBy") == "DateCreated,SortName,CommunityRating" -> "recent"
                    path.endsWith("/Items") -> "otherItems"
                    path.endsWith("/Shows/NextUp") -> "nextup"
                    else -> path
                }
                hits.getOrPut(kind) { AtomicInteger() }.incrementAndGet()
                if (kind == "latest" && latestStatus != 200) {
                    if (request.requestUrl!!.queryParameter("IncludeItemTypes") != null) return MockResponse().setResponseCode(latestStatus)
                    return if (browseStatus != 200) MockResponse().setResponseCode(browseStatus)
                        else MockResponse().setBody("""[{"Id":"fallback","Type":"Movie"}]""")
                }
                if (kind == "recent" && browseStatus != 200) return MockResponse().setResponseCode(browseStatus)
                val body = when (kind) {
                    "recent" -> """{"Items":[{"Id":"m1","Type":"Movie","Name":"新片"}]}"""
                    "views" -> """{"Items":[{"Id":"lib","Name":"电影","CollectionType":"movies"}],"TotalRecordCount":1}"""
                    "resume" -> """{"Items":[{"Id":"r1","Name":"漫长的季节","Type":"Movie","ProviderIds":{"Tmdb":"5"},"UserData":{"PlaybackPositionTicks":100,"LastPlayedDate":"2026-10-24T10:00:00Z"}}],"TotalRecordCount":1}"""
                    "latest" -> """[{"Id":"m1","Name":"沙丘2","Type":"Movie","ProviderIds":{"Tmdb":"693134"},"DateCreated":"2026-10-20T00:00:00Z"}]"""
                    "nextup", "otherItems" -> """{"Items":[],"TotalRecordCount":0}"""
                    else -> return MockResponse().setResponseCode(404)
                }
                return MockResponse().setBody(body).setHeader("Content-Type", "application/json")
            }
        }
        server.start()
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), ZmbyDatabase::class.java).build()
    }

    @After fun stop() {
        db.close()
        runCatching { server.shutdown() }
    }

    private fun feed(): Pair<HomeFeed, HomeServers> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val url = server.url("/").toString().trimEnd('/')
        val line = ServerLine("l", "主线路", url)
        registry = ServerRegistry(MemoryRegistryStore(listOf(ServerConfig("s1", "家里 NAS", listOf(line), "l", "u", "t"))))
        val emby = EmbyClient(OkHttpClient(), ClientInfo(device = "test", deviceId = "d", version = "1"))
        val store = LocalStore(db, emby.json) { now }
        library = Library(context, emby, registry, SessionStore(context), MemoryCapsStore(), store)
        return HomeFeed(library, FanOut(registry), store) to HomeServers(listOf("s1"), listOf("s1"), mapOf("s1" to 0))
    }

    @Test fun `在看 is asked again after two minutes, from the player at once, otherwise not`() = runBlocking {
        val (home, servers) = feed()
        home.refresh(servers, now = now)
        now += 60_000
        home.refresh(servers, now = now)
        assertEquals("back to home within two minutes asks nothing", 1, count("resume"))
        home.refresh(servers, now = now, watchingForce = true)
        assertEquals("back from the player always asks", 2, count("resume"))
        home.watching.invalidate()
        home.refresh(servers, now = now)
        assertEquals("a watch operation makes the next refresh ask", 3, count("resume"))
        now += WatchingFeed.REFRESH_MS
        home.refresh(servers, now = now)
        assertEquals(4, count("resume"))
    }

    @Test fun `latest is not asked again within ten minutes, resume after two`() = runBlocking {
        val (home, servers) = feed()
        home.refresh(servers, now = now)
        now += 5 * 60_000
        home.refresh(servers, now = now)
        assertEquals(2, count("resume"))
        assertEquals(2, count("nextup"))
        assertEquals("cached for ten minutes", 1, count("recent"))
        now += 6 * 60_000
        home.refresh(servers, now = now)
        assertEquals(2, count("recent"))
        // The libraries are asked once (memory for ten minutes, the store for offline starts).
        assertEquals(1, count("views"))
    }

    @Test fun `latest errors leave cached rows visible and other server requests available`() = runBlocking {
        val (home, servers) = feed()
        val onlyLatest = servers.copy(watch = emptyList())
        home.refresh(onlyLatest, now = now)
        home.refreshServer("s1", now = now)
        latestStatus = 500
        browseStatus = 500
        repeat(2) {
            home.refresh(onlyLatest, force = true, now = now)
            home.refreshServer("s1", force = true, now = now)
        }
        assertEquals(false, registry.isCooling("s1"))
        assertEquals(null, registry.get("s1")?.lastError)
        assertEquals("m1", home.rows(onlyLatest).first().latest.single().item.id)
        assertEquals("m1", home.serverHome("s1").first().latest.getValue("lib").single().item.id)
        browseStatus = 200
        home.refresh(onlyLatest, force = true, now = now)
        home.refreshServer("s1", force = true, now = now)
        assertEquals("m1", home.rows(onlyLatest).first().latest.single().item.id)
        assertEquals(listOf("m1"), home.serverHome("s1").first().recent.map { it.item.id })
        assertEquals("fallback", home.serverHome("s1").first().latest.getValue("lib").single().item.id)
    }

    @Test fun `home library switch updates subscribed rows while views are cached`() = runBlocking {
        val (home, _) = feed()
        home.refreshServer("s1", now = now)
        val rows = home.serverHome("s1").produceIn(this)
        try {
            assertEquals("lib", rows.receive().libraries.single().item.id)
            library.setOnHome("s1", "lib", false)
            assertEquals(emptyList<String>(), kotlinx.coroutines.withTimeout(3000) { rows.receive() }.libraries.map { it.item.id })
            library.setOnHome("s1", "lib", true)
            assertEquals("lib", kotlinx.coroutines.withTimeout(3000) { rows.receive() }.libraries.single().item.id)
            assertEquals(1, count("views"))
        } finally {
            rows.cancel()
        }
    }

    @Test fun `a server outside 观看记录来源 is not asked for resume or next up`() = runBlocking {
        val other = MockWebServer()
        val otherHits = ConcurrentHashMap<String, AtomicInteger>()
        other.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                otherHits.getOrPut(request.requestUrl!!.encodedPath.substringAfterLast('/')) { AtomicInteger() }.incrementAndGet()
                return MockResponse().setBody("""{"Items":[],"TotalRecordCount":0}""")
            }
        }
        other.start()
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val configs = listOf(
                ServerConfig("s1", "家里 NAS", listOf(ServerLine("l", "主线路", server.url("/").toString().trimEnd('/'))), "l", "u", "t"),
                ServerConfig("s2", "朋友的服", listOf(ServerLine("l", "主线路", other.url("/").toString().trimEnd('/'))), "l", "u", "t"),
            )
            val registry = ServerRegistry(MemoryRegistryStore(configs))
            val sources = app.zmby.data.DataSources(registry, persist = {}, providerKey = { null })
            sources.load(emptyList(), migrated = true) {}
            sources.set(app.zmby.data.SourceFeature.WatchHistory, "s2", false)
            val emby = EmbyClient(OkHttpClient(), ClientInfo(device = "test", deviceId = "d", version = "1"))
            val store = LocalStore(db, emby.json) { now }
            val library = Library(context, emby, registry, SessionStore(context), MemoryCapsStore(), store)
            val home = HomeFeed(library, FanOut(registry), store)
            home.refresh(HomeServers(sources.servers(app.zmby.data.SourceFeature.WatchHistory), listOf("s1"), mapOf("s1" to 0, "s2" to 1)), now = now)
            assertEquals(1, count("resume"))
            assertEquals(0, otherHits["Resume"]?.get() ?: 0)
            assertEquals(0, otherHits["NextUp"]?.get() ?: 0)
        } finally {
            other.shutdown()
        }
    }

    @Test fun `rows show from the store before and without the servers`() = runBlocking {
        val (home, servers) = feed()
        home.refresh(servers, now = now)
        server.shutdown()
        val (offline, _) = feed()
        val rows = offline.rows(servers).first()
        assertEquals(listOf("r1"), rows.watching.map { it.target?.item?.id })
        assertEquals(listOf("m1"), rows.latest.map { it.item.id })
        // A refresh against the dead server leaves them in place.
        offline.refresh(servers, force = true, now = now)
        assertEquals(listOf("m1"), offline.rows(servers).first().latest.map { it.item.id })
    }
}
