package app.zmby.aggregate

import app.zmby.data.Library
import app.zmby.data.ServerItem
import app.zmby.emby.BaseItemDto
import app.zmby.log.ZLog
import app.zmby.store.Freshness
import app.zmby.store.LocalStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

data class HomeRows(
    /** 在看 (ui-spec §2.18): one card per work, the same list as the 在看 page. */
    val watching: List<WatchCard>,
    val latest: List<ServerItem>,
    /** How many servers have the work behind a 最新添加 card, by [ServerItem.key]. */
    val latestCopies: Map<String, Int> = emptyMap(),
    /** Some row has been fetched before (cached or now), so empty rows mean empty. */
    val loaded: Boolean = false,
) {
    companion object { val EMPTY = HomeRows(emptyList(), emptyList()) }
}

/** Pure merging of the home rows, separate from fetching so it can be tested. */
object HomeMerge {
    /** 最新添加 across servers: merged into works (strong IDs only), newest first; [copies] counts servers. */
    fun latest(hits: List<Hit>, limit: Int = 40): Pair<List<ServerItem>, Map<String, Int>> {
        val merged = Merger.merge(hits)
        // A work is as new as its newest copy: added on any server just now is "latest".
        data class Row(val lead: Hit, val servers: Int, val added: String)
        val rows = merged.works.map { w -> Row(w.lead, w.servers, w.entries.maxOf { it.item.dateCreated.orEmpty() }) } +
            merged.unmerged.map { Row(it, 1, it.item.dateCreated.orEmpty()) }
        val sorted = rows.sortedWith(compareByDescending<Row> { it.added }.thenBy { it.lead.order }).take(limit)
        return sorted.map { it.lead.ref } to sorted.associate { it.lead.ref.key to it.servers }
    }
}

/** One server's own home (ui-spec §2.1 首页来源切换): its libraries and each library's newest items. */
data class ServerHome(
    val server: String,
    val libraries: List<ServerItem>,
    /** Per library id, newest first. */
    val latest: Map<String, List<ServerItem>>,
    /** The server's newest items across its libraries, for the hero. */
    val recent: List<ServerItem>,
    val loaded: Boolean,
)

/**
 * Which servers each home row asks, in priority order: [order] is 首页与影视来源's (最新添加, 主推区),
 * [watchOrder] 观看记录来源's (在看). Each follows the server page's order until sorted by hand.
 */
data class HomeServers(val watch: List<String>, val latest: List<String>, val order: Map<String, Int>, val watchOrder: Map<String, Int> = order)

/**
 * The home rows (ui-spec §2.1), local first (local-data spec): [rows] merges what the store holds
 * for 在看 ([WatchingFeed]) and each server's 最新添加 and changes as the store does; [refresh] asks the
 * servers through [fanOut] (8-second list timeout) and writes their answers to the store. A slow or
 * failed server keeps its last rows; nothing is cleared.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class HomeFeed(private val library: Library, private val fanOut: FanOut, private val store: LocalStore,
    discProgress: app.zmby.playback.DiscProgressStore? = null) {
    val watching = WatchingFeed(library, fanOut, store, discProgress)

    private val retryAfter = ConcurrentHashMap<String, Long>()

    private suspend fun due(keys: List<String>, force: Boolean, now: Long): Set<String> {
        if (force) return keys.toSet()
        val dates = store.fetchedAt(keys)
        return keys.filterTo(mutableSetOf()) { key ->
            (retryAfter[key] ?: 0L) <= now && Freshness.due(Freshness.Kind.Latest, dates[key], now)
        }
    }

    fun rows(
        servers: HomeServers,
        cards: Flow<List<WatchCard>> = watching.cards(servers.watch, servers.watchOrder),
        additions: Flow<HomeRows> = latestRows(servers),
    ): Flow<HomeRows> {
        val watchLoaded = store.db.lists().listsFlow(servers.watch.map(WatchingFeed::resumeKey))
            .map { rows -> rows.any { it.fetchedAt > 0 } }.distinctUntilChanged()
        return kotlinx.coroutines.flow.combine(cards, additions, watchLoaded) { watching, latest, loaded ->
            latest.copy(watching = watching, loaded = latest.loaded || loaded || watching.isNotEmpty())
        }.flowOn(Dispatchers.Default)
    }

    fun latestRows(servers: HomeServers): Flow<HomeRows> {
        val keys = servers.latest.map(::latestKey)
        return store.listsFlow(keys).map { lists ->
            val hits = servers.latest.flatMap { s -> lists[latestKey(s)]?.items.orEmpty().filterNot { it.item.type == "Episode" }.mapIndexed { i, r -> Hit(r, servers.order[s] ?: Int.MAX_VALUE, i) } }
            val (items, copies) = HomeMerge.latest(hits)
            HomeRows(emptyList(), items, copies, lists.values.any { it.fetchedAt > 0 })
        }.flowOn(Dispatchers.Default)
    }

    /**
     * Asks the servers again: 在看 every time (local-data spec: entering home, back from
     * the player), 最新添加 only when older than ten minutes unless [force]. Returns each server's
     * fresh 最新添加 (for its pinyin probe).
     */
    suspend fun refresh(servers: HomeServers, force: Boolean = false, now: Long = System.currentTimeMillis(), watchingForce: Boolean = force): Map<String, List<BaseItemDto>> = kotlinx.coroutines.withContext(Dispatchers.Default) {
        val keys = due(servers.latest.map(::latestKey), force, now)
        val latestDue = servers.latest.filter { latestKey(it) in keys }
        val fresh = ConcurrentHashMap<String, List<BaseItemDto>>()
        launch { watching.refresh(servers.watch, watchingForce, now) }
        latestDue.forEach { server ->
            launch {
                refreshLatest(server, latestKey(server), now) { library.latest(server) }?.let { fresh[server] = it }
            }
        }
        fresh
    }

    /**
     * 主推区 from the servers (ui-spec §2.1): each server's stored suggestions and film
     * recommendations, as (suggestions, recommendations) by server; changes as the store does.
     */
    fun heroLists(servers: List<String>): Flow<Pair<Map<String, List<BaseItemDto>>, Map<String, List<BaseItemDto>>>> =
        store.listsFlow(servers.flatMap { listOf(suggestionsKey(it), recommendationsKey(it)) }).map { lists ->
            servers.associateWith { s -> lists[suggestionsKey(s)]?.items.orEmpty().map { it.item } } to
                servers.associateWith { s -> lists[recommendationsKey(s)]?.items.orEmpty().map { it.item } }
        }.flowOn(Dispatchers.Default)

    /**
     * Asks [servers] for their suggestions and film recommendations when older than ten minutes (or
     * [force]). A server without the endpoints, or one that fails them, stores nothing for that
     * list, so the hero quietly falls back to the latest additions. Read-only requests.
     */
    suspend fun refreshHero(servers: List<String>, force: Boolean = false, now: Long = System.currentTimeMillis()) {
        val keys = due(servers.map(::suggestionsKey), force, now)
        val due = servers.filter { suggestionsKey(it) in keys }
        if (due.isEmpty()) return
        suspend fun <T> quietly(what: String, server: String, call: suspend () -> List<T>): List<T> = try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ZLog.d(TAG, "$what of ${library.status(server)?.name}: ${e.message}")
            emptyList()
        }
        fanOut.run(due, FanOut.LIST_TIMEOUT_MS) { s ->
            quietly("suggestions", s) { library.suggestions(s) } to quietly("movie recommendations", s) { library.movieRecommendations(s) }
        }.collect { o ->
            if (o is Outcome.Ok) {
                store.putList(suggestionsKey(o.server), o.server, o.value.first)
                store.putList(recommendationsKey(o.server), o.server, o.value.second)
            }
        }
    }

    /** [server]'s own home from the store: libraries (home switch on) and their newest items. */
    fun serverHome(server: String): Flow<ServerHome> =
        kotlinx.coroutines.flow.combine(store.listsFlow(listOf(viewsKey(server))), library.hiddenHomeLibraries) { lists, hidden ->
            val libraries = library.homeLibraries(server, lists[viewsKey(server)]?.items.orEmpty().map { it.item }, hidden)
            libraries to hidden.none { it.startsWith("$server|") }
        }
            .distinctUntilChanged()
            .flatMapLatest { (libs, allVisible) ->
                val keys = libs.map { latestKey(server, it.id) }
                store.listsFlow(if (allVisible) keys + latestKey(server) else keys).map { lists ->
                    val latest = libs.associate { it.id to lists[latestKey(server, it.id)]?.items.orEmpty() }
                    val recent = (lists[latestKey(server)]?.takeIf { it.fetchedAt > 0 }?.items
                        ?: latest.values.flatten().distinctBy { it.item.id }.sortedByDescending { it.item.dateCreated.orEmpty() })
                        .filterNot { it.item.type == "Episode" }
                    ServerHome(server, libs.map { ServerItem(server, it) }, latest, recent, lists.values.any { it.fetchedAt > 0 })
                }
            }.flowOn(Dispatchers.Default)

    /** One server's home: the newest of each library (one Latest request per library), when older than ten minutes. */
    suspend fun refreshServer(server: String, force: Boolean = false, now: Long = System.currentTimeMillis()) = kotlinx.coroutines.withContext(Dispatchers.Default) {
        val libs = try { library.libraries(server, force).filter { it.onHome } } catch (e: CancellationException) { throw e } catch (e: Exception) {
            ZLog.w(TAG, "libraries of ${library.status(server)?.name}: ${e.message}"); return@withContext
        }
        val keys = due(libs.map { latestKey(server, it.id) }, force, now)
        val due = libs.filter { latestKey(server, it.id) in keys }
        val slots = kotlinx.coroutines.sync.Semaphore(2)
        due.map { lib ->
            launch {
                slots.acquire()
                try {
                    refreshLatest(server, latestKey(server, lib.id), now) { library.latestIn(lib) }
                } finally {
                    slots.release()
                }
            }
        }
    }

    private suspend fun refreshLatest(server: String, key: String, now: Long, load: suspend () -> List<ServerItem>): List<BaseItemDto>? {
        return when (val result = fanOut.homeSection(server) { load() }) {
            is Outcome.Ok -> result.value.map { it.item }.also {
                store.putList(key, server, it)
                retryAfter.remove(key)
            }
            is Outcome.Failed -> {
                retryAfter[key] = now + 60_000L
                ZLog.w(TAG, "latest of ${library.status(server)?.name}: ${result.error.message}")
                null
            }
            is Outcome.Skipped -> null
        }
    }

    companion object {
        private const val TAG = "Home"
        fun latestKey(server: String) = "latest:$server"
        fun latestKey(server: String, libraryId: String) = "latest:$server:$libraryId"
        fun viewsKey(server: String) = "views:$server"
        fun suggestionsKey(server: String) = "hero:suggestions:$server"
        fun recommendationsKey(server: String) = "hero:recommendations:$server"
    }
}
