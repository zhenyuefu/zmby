package app.zmby.store

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.zmby.emby.BaseItemDto
import app.zmby.emby.PersonDto
import app.zmby.emby.UserItemData
import app.zmby.favorites.Favorite
import app.zmby.favorites.FavoriteInstance
import app.zmby.favorites.Favorites
import app.zmby.favorites.FavoritesState
import app.zmby.favorites.PendingWrite
import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LocalStoreTest {
    private lateinit var db: ZmbyDatabase
    private lateinit var store: LocalStore
    private var now = 1_000_000L
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    @Before fun open() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), ZmbyDatabase::class.java).allowMainThreadQueries().build()
        store = LocalStore(db, json) { now }
    }

    @After fun close() = db.close()

    @Test fun movieFindsOfflineCopyAndRejectsConflictingIds() = runBlocking {
        val open = app.zmby.data.ServerItem("a", movie("1", "film").copy(providerIds = mapOf("Tmdb" to "10", "Imdb" to "tt123")))
        val offline = open.copy(server = "b", item = open.item.copy(id = "2"))
        val other = open.copy(server = "c", item = open.item.copy(id = "3", providerIds = mapOf("Tmdb" to "10", "Imdb" to "tt456")))
        val data = UserItemData(playbackPositionTicks = 123, lastPlayedDate = java.time.Instant.ofEpochMilli(now).toString())
        store.recordStop(offline, data, now)
        store.recordStop(other, data.copy(playbackPositionTicks = 999), now)
        val restarted = LocalStore(db, json)
        val copies = restarted.playbackCopies(listOf(open), listOf(open)).first()
        assertEquals(listOf(offline.key), copies.map { it.key })
        assertEquals(123L, copies.single().item.userData?.playbackPositionTicks)
        assertEquals(emptyList<app.zmby.data.ServerItem>(), restarted.playbackCopies(listOf(open), emptyList()).first())
    }

    private fun movie(id: String, name: String, tmdb: String? = "27205", overview: String? = null) = BaseItemDto(
        id = id, name = name, type = "Movie", overview = overview, productionYear = 2010,
        providerIds = tmdb?.let { mapOf("Tmdb" to it) }.orEmpty(), imageTags = mapOf("Primary" to "p$id"),
    )

    @Test fun `progress reports survive as the newest per copy, oldest first, and are pruned`() = runBlocking {
        store.putReport("a", "1", 100, played = false, at = 10)
        store.putReport("b", "2", 0, played = true, at = 20)
        store.putReport("a", "1", 300, played = false, at = 30)
        val all = store.recentReports(10)
        assertEquals(listOf("b:2", "a:1"), all.keys.toList())
        assertEquals(300L, all.getValue("a:1").playbackPositionTicks)
        assertEquals(true, all.getValue("b:2").played)
        assertEquals(java.time.Instant.ofEpochMilli(30).toString(), all.getValue("a:1").lastPlayedDate)
        assertEquals(listOf("a:1"), store.recentReports(1).keys.toList())
        repeat(600) { i -> store.putReport("c", "$i", 1, played = false, at = 100L + i) }
        assertEquals(512, store.recentReports(1000).size)
    }

    @Test fun `items keep their work key and what an earlier detail fetch stored`() = runBlocking {
        store.putDetail("a", movie("1", "Inception").copy(people = listOf(PersonDto("p1", "Leonardo DiCaprio", "Cobb", "Actor"))))
        store.putItems("a", listOf(movie("1", "Inception")))
        val row = db.works().instance("a", "1")!!
        assertEquals("movie:tmdb:27205", row.workKey)
        assertNotNull("a list update must not drop the full item", row.detailJson)
    }

    @Test fun `a work first keyed by its item moves to the external key once scraped`() = runBlocking {
        store.putDetail("a", movie("1", "Some.Film.2025", tmdb = null))
        assertEquals("item:a:1", db.works().instance("a", "1")!!.workKey)
        store.putItems("a", listOf(movie("1", "Some Film", tmdb = "777")))
        assertEquals("movie:tmdb:777", db.works().instance("a", "1")!!.workKey)
    }

    @Test fun `server copies of one work are stored per server and never merged`() = runBlocking {
        store.putDetail("en", movie("1", "Inception", overview = "A thief"))
        store.putDetail("cn", movie("9", "盗梦空间", overview = "盗贼"))
        assertNull("no merged work row is written", db.works().meta("movie:tmdb:27205"))
        assertEquals("Inception", store.detail("en", "1")!!.item.name)
        assertEquals("盗梦空间", store.detail("cn", "9")!!.item.name)
    }

    @Test fun `lists come back in order and empty when never fetched`() = runBlocking {
        store.putList("latest:a", "a", listOf(movie("2", "B"), movie("1", "A")), total = 40)
        val lists = store.listsFlow(listOf("latest:a", "latest:b")).first()
        assertEquals(listOf("2", "1"), lists["latest:a"]!!.items.map { it.item.id })
        assertEquals(40, lists["latest:a"]!!.total)
        assertEquals(now, lists["latest:a"]!!.fetchedAt)
        assertEquals(0L, lists["latest:b"]!!.fetchedAt)
        // A newer answer replaces the list, it does not append.
        store.putList("latest:a", "a", listOf(movie("3", "C")))
        assertEquals(listOf("3"), store.list("latest:a")!!.items.map { it.item.id })
    }

    @Test fun `the player's report changes the cached item at once`() = runBlocking {
        store.putList("resume:a", "a", listOf(movie("1", "A").copy(userData = UserItemData(playbackPositionTicks = 10))))
        store.recordProgress("a", "1", 6_000_000_000, played = false)
        val item = store.list("resume:a")!!.items.single().item
        assertEquals(6_000_000_000, item.userData!!.playbackPositionTicks)
        assertNotNull(item.userData!!.lastPlayedDate)
    }

    @Test fun `progress of the copies on screen follows the 在看 lists, keyed by server and item`() = runBlocking {
        store.putDetail("a", movie("1", "A").copy(userData = UserItemData(playbackPositionTicks = 10, lastPlayedDate = "2026-11-01T08:00:00Z")))
        store.putItems("b", listOf(movie("1", "A")))
        val refs = listOf(app.zmby.data.ServerItem("a", movie("1", "A")), app.zmby.data.ServerItem("c", movie("1", "A")))
        assertEquals(setOf("a:1"), store.progressFlow(refs).first().keys)
        store.putList("resume:a", "a", listOf(movie("1", "A").copy(userData = UserItemData(playbackPositionTicks = 99, lastPlayedDate = "2026-11-02T08:00:00Z"))))
        assertEquals(99L, store.progressFlow(refs).first()["a:1"]!!.playbackPositionTicks)
        assertEquals(emptyMap<String, UserItemData>(), store.progressFlow(emptyList()).first())
    }

    @Test fun `LRU drops the oldest rows but keeps favourites, watchlist and resume`() = runBlocking {
        for (i in 1..6) { now = i.toLong(); store.putItems("a", listOf(movie("$i", "M$i", tmdb = "$i"))) }
        store.putList("resume:a", "a", listOf(movie("1", "M1", tmdb = "1"))).also { db.works().touchInstance("a", "1", 0) }
        store.saveFavorites(FavoritesState(listOf(Favorite("movie:tmdb:2", "M2", null, "Movie", 1, 1, instances = listOf(FavoriteInstance("a", "2"))))))
        db.watchlist().upsert(WatchlistRow("movie:tmdb:3", "M3", null, "Movie", addedAt = 1))
        store.trim(max = 4)
        val left = (1..6).filter { db.works().instance("a", "$it") != null }
        // Two over the cap: the oldest unreferenced ones (4 and 5) go; 1, 2 and 3 are referenced.
        assertEquals(listOf(1, 2, 3, 6), left)
    }

    @Test fun `deleting a server deletes its rows only`() = runBlocking {
        store.putList("latest:a", "a", listOf(movie("1", "A")))
        store.putList("latest:b", "b", listOf(movie("1", "A")))
        store.deleteServer("a")
        assertNull(db.works().instance("a", "1"))
        assertNotNull(db.works().instance("b", "1"))
        assertTrue(store.list("latest:a") == null)
        assertEquals(1, store.list("latest:b")!!.items.size)
    }

    @Test fun `favourites round-trip with tombstones, queue and last pulls`() = runBlocking {
        assertNull(store.loadFavorites())
        val state = FavoritesState(
            favorites = listOf(
                Favorite("movie:tmdb:1", "沙丘2", 2024, "Movie", 10, 20, null, listOf(FavoriteInstance("a", "1", synced = true), FavoriteInstance("b", "7")), "tag"),
                Favorite("movie:tmdb:2", "旧的", null, "Movie", 1, 5, removedAt = 5),
            ),
            queue = listOf(PendingWrite("b", "7", true, attempts = 2)),
            lastPull = mapOf("a" to 15L),
        )
        store.saveFavorites(state)
        val back = store.loadFavorites()!!
        assertEquals(state.favorites.sortedBy { it.workKey }, back.favorites.sortedBy { it.workKey })
        assertEquals(state.queue, back.queue)
        assertEquals(state.lastPull, back.lastPull)
    }

    @Test fun `the P2 favourites JSON still reads`() {
        val old = """{"favorites":[{"workKey":"movie:tmdb:1","title":"沙丘2","type":"Movie","addedAt":1,"updatedAt":1,"instances":[{"server":"a","itemId":"1","synced":true}]}],"queue":[],"lastPull":{"a":5}}"""
        val state = Favorites.decodeJson(old)!!
        assertEquals("沙丘2", state.favorites.single().title)
        assertEquals(5L, state.lastPull["a"])
        assertNull(Favorites.decodeJson("not json"))
    }
}
