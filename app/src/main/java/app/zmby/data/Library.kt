package app.zmby.data

import app.zmby.media.discFormat
import app.zmby.media.forDisplayCache

import androidx.core.content.edit
import android.content.Context
import app.zmby.SessionStore
import app.zmby.aggregate.SearchSource
import app.zmby.aggregate.VersionSource
import app.zmby.emby.BaseItemDto
import app.zmby.emby.MediaSourceInfo
import app.zmby.emby.EmbyClient
import app.zmby.store.CachedList
import app.zmby.store.Freshness
import app.zmby.emby.ItemsResult
import app.zmby.emby.ServerSession
import app.zmby.emby.UaMode
import app.zmby.emby.UaSetting
import app.zmby.log.ZLog
import app.zmby.search.CandidateServer
import app.zmby.search.LocalTitle
import app.zmby.search.Pinyin
import app.zmby.search.PinyinProbe
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * An item and the server it came from. Every cross-server operation passes the pair: the same item
 * id on another server can be a different film (aggregation spec, 归属与标识).
 */
@kotlinx.serialization.Serializable
data class ServerItem(val server: String, val item: BaseItemDto) {
    val key: String get() = "$server:${item.id}"
}

/** Playback reports are newer than a cached resource directory; a newer server report still wins. */
fun ServerItem.withPlaybackProgress(progress: Map<String, app.zmby.emby.UserItemData>): ServerItem =
    withPlaybackProgress(progress[key])

internal fun ServerItem.withPlaybackProgress(local: app.zmby.emby.UserItemData?): ServerItem {
    if (local == null) return this
    fun time(value: String?) = app.zmby.emby.embyTime(value)
    val serverTime = time(item.userData?.lastPlayedDate)
    val localTime = time(local.lastPlayedDate) ?: return this
    if (serverTime != null && serverTime > localTime) return this
    val data = (item.userData ?: app.zmby.emby.UserItemData()).copy(
        playbackPositionTicks = local.playbackPositionTicks, played = local.played, lastPlayedDate = local.lastPlayedDate)
    return copy(item = item.copy(userData = data))
}

fun BaseItemDto.withSharedPlayback(data: app.zmby.emby.UserItemData?): BaseItemDto {
    if (data == null) return this
    return copy(userData = (userData ?: app.zmby.emby.UserItemData()).copy(
        playbackPositionTicks = if (data.played) 0 else data.playbackPositionTicks, played = data.played,
        lastPlayedDate = data.lastPlayedDate, playedPercentage = data.playedPercentage))
}

/** Two sets of progress records by [ServerItem.key]: per key the one played last; one without a time loses. */
fun newestProgress(a: Map<String, app.zmby.emby.UserItemData>, b: Map<String, app.zmby.emby.UserItemData>): Map<String, app.zmby.emby.UserItemData> {
    if (a.isEmpty()) return b
    if (b.isEmpty()) return a
    fun time(value: app.zmby.emby.UserItemData?) = app.zmby.emby.embyTime(value?.lastPlayedDate)
    return (a.keys + b.keys).associateWith { k ->
        val x = a[k]; val y = b[k]
        val tx = time(x); val ty = time(y)
        if (x == null || tx == null || ty != null && ty >= tx) y ?: x!! else x
    }
}

internal class ResourcesLoading : java.util.concurrent.TimeoutException("服务器仍在查找资源，请重试")

/** Prefer PlaybackInfo for display. A detail response can become ready before PlaybackInfo does. */
internal fun displaySourceAnswer(playback: List<MediaSourceInfo>, detail: List<MediaSourceInfo>): List<MediaSourceInfo> =
    when {
        playback.isEmpty() -> detail
        playback.all { it.loadingResource } && detail.any { !it.loadingResource } -> detail
        else -> {
            val byId = detail.associateBy { it.id }
            playback.map { source ->
                val hint = byId[source.id]?.let(::discFormat)
                if (hint != null && discFormat(source) == null) source.copy(videoType = hint.name) else source
            }
        }
    }

internal suspend fun resolveDisplaySources(initial: List<MediaSourceInfo>, reload: suspend () -> List<MediaSourceInfo>): List<MediaSourceInfo> {
    if (initial.none { it.loadingResource }) return initial
    for (wait in listOf(800L, 1_600L, 3_200L, 4_000L)) {
        kotlinx.coroutines.delay(wait)
        val sources = reload()
        if (sources.isNotEmpty() && sources.none { it.loadingResource }) return sources
    }
    throw ResourcesLoading()
}

data class LibraryView(val server: String, val id: String, val name: String, val collectionType: String?, val onHome: Boolean, val inSearch: Boolean)

/**
 * The data the screens read, over every server in the [registry]. Per-server calls name their
 * server; nothing here pages through a whole library.
 */
class Library(
    context: Context,
    val emby: EmbyClient,
    val registry: ServerRegistry,
    legacy: SessionStore,
    private val caps: ServerCapsStore,
    private val store: app.zmby.store.LocalStore? = null,
) : VersionSource, SearchSource {
    private val prefs = context.getSharedPreferences("libraries", Context.MODE_PRIVATE)
    private val historyPrefs = context.getSharedPreferences("search_history", Context.MODE_PRIVATE)
    private val versionPrefs = context.getSharedPreferences("picked_versions", Context.MODE_PRIVATE)

    init {
        migrate(legacy)
        // Auto found another identity for a server (a login, a ping or any request): keep it for the server.
        emby.onIdentityChange = { base, serverId, mode ->
            val id = serverId.ifEmpty { registry.ownerOf(base)?.id.orEmpty() }
            if (id.isNotEmpty()) {
                registry.recordIdentity(id, mode)
                ZLog.i(TAG, "${registry.get(id)?.name ?: id}: now spoken to as ${mode.label}")
            }
        }
    }

    /** The User-Agent for a URL on one of the servers (images, subtitles); null for other hosts. */
    fun agentFor(url: String): String? = registry.ownerOf(url)?.let { emby.clientInfo.identity(it.config.ua).userAgent }

    /** 服务器页 › User-Agent: a new choice starts detection afresh. */
    fun setUa(server: String, mode: UaMode, custom: String? = null) {
        registry.update(server) { it.copy(ua = UaSetting(mode = mode, detected = null, custom = custom ?: it.ua.custom)) }
    }

    /**
     * P0/P1 kept one login in `session.xml`. The first start of the multi-server build turns it into
     * the first registry entry and moves its per-server facts and library switches over; the old
     * file stays untouched, so an older build still finds its login.
     */
    private fun migrate(legacy: SessionStore) {
        if (registry.all.isNotEmpty() || prefs.getBoolean(KEY_MIGRATED, false)) return
        val old = legacy.load()
        if (old != null) {
            val config = registry.add(ServerRegistry.fromLegacy(old))
            caps.update(config.id) { caps.get(old.baseUrl) }
            prefs.edit {
                for (key in listOf(KEY_HOME_OFF, KEY_SEARCH_OFF)) {
                    val ids = prefs.getStringSet(key, emptySet())!!
                    putStringSet("${key}_v2", ids.map { "${config.id}|$it" }.toSet())
                }
            }
            ZLog.i(TAG, "moved the single login (${config.name}) into the server registry as ${config.id}")
        }
        prefs.edit { putBoolean(KEY_MIGRATED, true) }
    }

    val servers: StateFlow<List<ServerStatus>> get() = registry.servers

    fun status(server: String): ServerStatus? = registry.get(server)
    fun session(server: String): ServerSession = registry.session(server) ?: error("这台服务器已删除")

    /** Logs in and adds the server; the same Emby server and user only gains a line. */
    suspend fun addServer(url: String, user: String, password: String, name: String? = null, lineName: String? = null): ServerConfig {
        val s = emby.authenticate(url, user, password)
        if (s.ua.detected == UaMode.Official) ZLog.i(TAG, "${s.serverName ?: s.baseUrl} only let the official client in; it plays through the local relay")
        val line = ServerLine(ServerRegistry.newId(), lineName?.takeIf { it.isNotBlank() } ?: "主线路", s.baseUrl)
        val config = registry.add(
            ServerConfig(
                id = ServerRegistry.newId(),
                name = name?.takeIf { it.isNotBlank() } ?: s.serverName ?: ServerRegistry.hostOf(s.baseUrl),
                lines = listOf(line),
                lineId = line.id,
                userId = s.userId,
                token = s.accessToken,
                userName = user,
                embyServerId = s.serverId,
                ua = s.ua,
            ),
        )
        s.loginInfo?.let { caps.recordProduct(config.id, s.baseUrl, it) }
        runCatching { measure(config.id) }
        return config
    }

    /** Called after a server is deleted (its cached rows go too). */
    var onRemoved: ((String) -> Unit)? = null

    fun removeServer(id: String) {
        registry.remove(id)
        if (caps.get(id).morePlayLines.isNotEmpty()) caps.update(id) { it.copy(morePlayLines = emptyMap()) }
        onRemoved?.invoke(id)
        ZLog.i(TAG, "removed server $id")
    }

    /** When each item's full detail was last fetched (`server|id`), for [detailFresh]. */
    private val detailFetched = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Whether the stored full detail of [id] is recent enough to show without asking (performance plan RN ③). */
    fun detailFresh(server: String, id: String): Boolean =
        detailFetched["$server|$id"]?.let { System.currentTimeMillis() - it in 0 until DETAIL_FRESH_MS } == true

    fun markDetailFresh(server: String, id: String) { detailFetched["$server|$id"] = System.currentTimeMillis() }

    /** A watch operation changed [id]: the next detail page asks its server again. */
    fun invalidateDetail(server: String, id: String) { detailFetched.remove("$server|$id") }

    /** When every server was last measured; entering home measures again only after [MEASURE_INTERVAL_MS]. */
    private val measuredAt = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * 测速 on entering home (performance plan RH ①, RN ②): the first time after the process starts,
     * then at most every [MEASURE_INTERVAL_MS]; coming back from a detail page does not measure again.
     * Failures between measurements show through the requests themselves (FanOut health).
     */
    suspend fun measureIfDue() {
        val last = measuredAt.get()
        val now = System.currentTimeMillis()
        if (last != 0L && now - last < MEASURE_INTERVAL_MS) return
        if (!measuredAt.compareAndSet(last, now)) return
        measure()
    }

    /**
     * 测速: pings every line of [only] (or of every enabled server) and records health. Lines that
     * answer within [MEASURE_BATCH_MS] are published together, later ones as they come.
     */
    suspend fun measure(only: String? = null) = coroutineScope {
        if (only == null) measuredAt.set(System.currentTimeMillis())
        val targets = registry.enabled.filter { only == null || it.id == only }
        val pings = targets.flatMap { s -> s.config.lines.map { line -> s to line } }
            .map { (s, line) ->
                async {
                    val (ms, version) = emby.ping(line.url, s.config.ua, s.id) { info ->
                        if (registry.get(s.id)?.config?.lines?.any { it.id == line.id && it.url == line.url } == true)
                            caps.recordProduct(s.id, line.url, info)
                    }
                    ServerRegistry.Ping(s.id, line.id, ms, version)
                }
            }
        kotlinx.coroutines.withTimeoutOrNull(MEASURE_BATCH_MS) { pings.awaitAll() }
        val (completed, pending) = pings.partition { it.isCompleted }
        registry.recordLatencies(completed.awaitAll())
        pending.map { p -> async { registry.recordLatencies(listOf(p.await())) } }.awaitAll()
        Unit
    }

    private data class Views(val session: ServerSession, val at: Long, val items: List<BaseItemDto>)
    private val viewsCache = java.util.concurrent.ConcurrentHashMap<String, Views>()
    private val viewsLocks = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()

    suspend fun views(server: String, force: Boolean = false): List<BaseItemDto> = withContext(Dispatchers.Default) {
        val observed = viewsCache[server]
        viewsLocks.getOrPut(server) { kotlinx.coroutines.sync.Mutex() }.withLock {
            val session = session(server)
            val now = System.currentTimeMillis()
            val current = viewsCache[server]?.takeIf { it.session == session }
            if (current != null && (!force || current !== observed) && now - current.at in 0 until VIEWS_TTL_MS)
                return@withLock current.items
            val key = "views:$server"
            val cached = if (current == null) store?.list(key) else null
            if (!force && cached != null && now - cached.fetchedAt in 0 until VIEWS_TTL_MS) {
                val items = cached.items.map { it.item }
                viewsCache[server] = Views(session, cached.fetchedAt, items)
                return@withLock items
            }
            try {
                emby.views(session).items.also { items ->
                    store?.putList(key, server, items)
                    viewsCache[server] = Views(session, now, items)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                current?.items ?: cached?.items?.map { it.item } ?: throw e
            }
        }
    }

    suspend fun libraries(server: String, force: Boolean = false): List<LibraryView> {
        val homeOff = offSet("${KEY_HOME_OFF}_v2")
        val searchOff = offSet("${KEY_SEARCH_OFF}_v2")
        return views(server, force)
            .filter { it.collectionType == null || it.collectionType in VIDEO_COLLECTIONS }
            .map { LibraryView(server, it.id, it.name.orEmpty(), it.collectionType, "$server|${it.id}" !in homeOff, "$server|${it.id}" !in searchOff) }
    }

    private val homeOffFlow by lazy { kotlinx.coroutines.flow.MutableStateFlow(offSet("${KEY_HOME_OFF}_v2")) }
    val hiddenHomeLibraries: StateFlow<Set<String>> get() = homeOffFlow

    /** Of [views] (a server's top-level folders), the video libraries whose home switch is on. */
    fun homeLibraries(server: String, views: List<BaseItemDto>, homeOff: Set<String>): List<BaseItemDto> {
        return views.filter { (it.collectionType == null || it.collectionType in VIDEO_COLLECTIONS) && "$server|${it.id}" !in homeOff }
    }

    fun setOnHome(server: String, libraryId: String, on: Boolean) = toggle("${KEY_HOME_OFF}_v2", "$server|$libraryId", !on)
    fun setInSearch(server: String, libraryId: String, on: Boolean) = toggle("${KEY_SEARCH_OFF}_v2", "$server|$libraryId", !on)

    fun backupSwitches(server: String): Pair<List<String>, List<String>> {
        fun read(key: String) = offSet("${key}_v2").filter { it.startsWith("$server|") }.map { it.substringAfter('|') }
        return read(KEY_HOME_OFF) to read(KEY_SEARCH_OFF)
    }

    fun restoreSwitches(server: String, homeOff: List<String>, searchOff: List<String>) {
        for ((key, ids) in listOf(KEY_HOME_OFF to homeOff, KEY_SEARCH_OFF to searchOff)) {
            val all = offSet("${key}_v2").filter { it.startsWith("$server|") }.map { it.substringAfter('|') }
            (all + ids).distinct().forEach { id -> toggle("${key}_v2", "$server|$id", id in ids) }
        }
    }

    /** Library switches in memory; the file is written behind on [Disk]. */
    private val switchSets = HashMap<String, Set<String>>()

    private fun offSet(key: String): Set<String> = synchronized(switchSets) {
        switchSets.getOrPut(key) { prefs.getStringSet(key, emptySet())!!.toSet() }
    }

    private fun toggle(key: String, id: String, add: Boolean) {
        val next = synchronized(switchSets) {
            offSet(key).toMutableSet().apply { if (add) add(id) else remove(id) }.toSet().also { switchSets[key] = it }
        }
        if (key == "${KEY_HOME_OFF}_v2") homeOffFlow.value = next
        Disk.write { prefs.edit { putStringSet(key, next) } }
    }

    // ---- one server

    suspend fun resume(server: String): List<ServerItem> =
        emby.resume(session(server)).items.map { ServerItem(server, it) }.also(::note)

    /** 最新添加 from the server's libraries whose home switch is on. */
    suspend fun latest(server: String, perLibrary: Int = 24): List<ServerItem> = coroutineScope {
        val s = session(server)
        val libs = libraries(server)
        val enabled = libs.filter { it.onHome }
        val items = if (enabled.isEmpty()) emptyList() else if (enabled.size == libs.size) {
            // One bounded request for the whole server, instead of a burst for every library.
            emby.recentWorks(s, null, perLibrary)
        } else {
            val slots = Semaphore(2)
            enabled.map { lib -> async {
                slots.withPermit { emby.recentWorks(s, lib.id, perLibrary) }
            } }.flatMap { it.await() }
        }
        items
            .distinctBy { it.id }
            .map { ServerItem(server, it) }
            .also(::note)
    }

    /** 最新 of one library (a server's own home). */
    suspend fun latestIn(lib: LibraryView, limit: Int = 24): List<ServerItem> =
        emby.latest(session(lib.server), lib.id, limit, lib.collectionType).distinctBy { it.id }.map { ServerItem(lib.server, it) }.also(::note)

    suspend fun nextUp(server: String, limit: Int = 24): List<ServerItem> =
        emby.nextUp(session(server), null, limit = limit).items.map { ServerItem(server, it) }.also(::note)

    /** One page of a browse grid on one server; [parentId] narrows it to one library, [query] sorts and filters. */
    suspend fun browse(server: String, types: String, favorites: Boolean, parentId: String? = null, start: Int = 0, limit: Int = PAGE, query: Map<String, String> = emptyMap()): ItemsResult =
        emby.browse(session(server), types, favorites, start = start, limit = limit, parentId = parentId, query = query).also { r -> note(r.items.map { ServerItem(server, it) }) }

    suspend fun completeFavorites(server: String): List<BaseItemDto> =
        emby.completeFavorites(session(server)).also { items -> note(items.map { ServerItem(server, it) }) }

    /**
     * Where titles starting with [letter] begin in a browse grid sorted by name: the number of items
     * before it (`NameLessThan`, Limit=0), one request. "#" is the top.
     */
    suspend fun indexOfLetter(server: String, types: String, parentId: String?, query: Map<String, String>, letter: String): Int {
        if (letter == "#") return 0
        return emby.browse(session(server), types, false, start = 0, limit = 0, parentId = parentId, query = query + ("NameLessThan" to letter)).totalRecordCount
    }

    /** Films and series with [server]'s person [personId], with People for the person's part. */
    suspend fun worksOf(server: String, personId: String): List<BaseItemDto> =
        emby.itemsWithPerson(session(server), personId).items.filter { it.type == "Movie" || it.type == "Series" }

    suspend fun genres(server: String, parentId: String?, types: String): List<String> =
        emby.genres(session(server), parentId, types).items.mapNotNull { it.name?.takeIf(String::isNotBlank) }

    /** A collection's films (and series), oldest first. */
    suspend fun collectionItems(server: String, collectionId: String): CachedList {
        val page = emby.collectionItems(session(server), collectionId)
        val key = "collection:$server:$collectionId"
        val items = page.items.map { ServerItem(server, it) }.also(::note)
        val total = maxOf(page.totalRecordCount, items.size)
        store?.putList(key, server, page.items, total)
        return CachedList(key, items, total, System.currentTimeMillis())
    }

    /**
     * The collections on [server] holding [itemId], each with its titles (电影详情 › 合集). At most
     * three are opened, and only those whose titles include [itemId] are kept: a server that ignores
     * `ListItemIds` answers with collections the film is not in.
     */
    suspend fun collectionsOf(server: String, itemId: String): List<Pair<ServerItem, CachedList>> = coroutineScope {
        // A server seen ignoring ListItemIds is not asked again for a day: its answer is any three
        // collections, four requests per film opened for almost never a hit (performance plan RN).
        ignoresListItemIds[server]?.let { if (System.currentTimeMillis() - it < DAY_MS) return@coroutineScope emptyList() }
        val s = session(server)
        val boxes = emby.collectionsOf(s, itemId).items.filter { it.type == "BoxSet" && it.id != itemId }.take(3)
        val opened = boxes.map { box ->
            async { ServerItem(server, box) to membersForMovie(server, s, box.id, itemId) }
        }.awaitAll()
        val found = opened.filter { (_, films) -> films.items.any { it.item.id == itemId } }
        if (found.size < opened.size) {
            ZLog.i("Library", "${status(server)?.name} ignores ListItemIds; collections of a film not asked for a day")
            ignoresListItemIds[server] = System.currentTimeMillis()
        }
        note(found.flatMap { (box, films) -> listOf(box) + films.items })
        found
    }

    private val sharedCollectionItems = app.zmby.net.RequestCache<List<String>, CachedList>(32, { Freshness.BROWSE_MS })

    private suspend fun membersForMovie(server: String, session: ServerSession, boxId: String, movieId: String): CachedList {
        val key = "collection:$server:$boxId"
        val cached = store?.list(key)
        if (cached != null && cached.items.any { it.item.id == movieId } &&
            !Freshness.due(Freshness.Kind.Browse, cached.fetchedAt, System.currentTimeMillis())) return cached
        return sharedCollectionItems.get(listOf(server, session.userId, session.baseUrl, boxId)) {
            collectionItems(server, boxId)
        }
    }

    /** Servers whose collections answer ignored ListItemIds, and when that was seen. */
    private val ignoresListItemIds = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val DAY_MS = 24 * 60 * 60 * 1000L

    /**
     * Which sorts and filters [server] honours for one browse grid (浏览页筛选): Limit=0 counts with
     * each filter against the library's total, the years it lists, and the first page of three sorts.
     * About a dozen small requests, at most three at a time; a failed one leaves its filter offered.
     */
    suspend fun probeFilters(server: String, types: String, parentId: String?, genres: List<String>, now: Long): BrowseFilters = coroutineScope {
        val s = session(server)
        val slots = Semaphore(3)
        suspend fun count(query: Map<String, String>): Int? = slots.withPermit {
            runCatching { emby.browse(s, types, false, start = 0, limit = 0, parentId = parentId, query = query).totalRecordCount }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        }
        val total = count(emptyMap()) ?: throw java.io.IOException("no total")
        val played = async { count(mapOf("Filters" to "IsPlayed")) }
        val unplayed = async { count(mapOf("Filters" to "IsUnplayed")) }
        val favorite = async { count(mapOf("Filters" to "IsFavorite")) }
        val uhd = async { count(mapOf("Is4K" to "true")) }
        val genreCount = async { genres.firstOrNull()?.let { count(mapOf("Genres" to it)) } }
        val sorts = BrowseFilters.SORT_PROBES.map { sort ->
            async {
                slots.withPermit {
                    runCatching {
                        val page = emby.browse(s, types, false, start = 0, limit = 12, parentId = parentId,
                            query = mapOf("SortBy" to sort.sortBy, "SortOrder" to if (sort.descendingByDefault) "Descending" else "Ascending")).items
                        // A page that cannot tell (identical ratings, too few dates) is no evidence either way.
                        SortCheck.verdict(page, sort, sort.descendingByDefault)?.let { sort to it }
                    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
                }
            }
        }
        val years = slots.withPermit {
            runCatching { emby.queryFilters(s, parentId, types).years }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrNull()
        }
        val newest = years?.let(BrowseFilters::decadesOf)?.firstOrNull() ?: BrowseQuery.DECADES.first()
        val yearCount = count(mapOf("Years" to (newest..newest + 9).joinToString(",")))
        BrowseFilters.from(
            BrowseFilterProbe(
                total = total, played = played.await(), unplayed = unplayed.await(), favorite = favorite.await(), uhd = uhd.await(),
                years = years, yearCount = yearCount, genreCount = genreCount.await(), sortsKept = sorts.mapNotNull { it.await() }.toMap(),
            ),
            now,
        )
    }

    /** Searches the server's libraries whose search switch is on; one request when all of them are. */
    override suspend fun search(server: String, term: String): List<BaseItemDto> = coroutineScope {
        val s = session(server)
        val libs = libraries(server)
        val enabled = libs.filter { it.inSearch }
        val items = if (enabled.size == libs.size) {
            emby.search(s, term).items
        } else {
            val slots = Semaphore(2)
            enabled.map { lib -> async { slots.withPermit { emby.search(s, term, parentId = lib.id).items } } }.flatMap { it.await() }.distinctBy { it.id }
        }
        items.also { note(it.map { i -> ServerItem(server, i) }) }
    }

    suspend fun resourceItem(server: String, id: String): BaseItemDto = emby.resourceItem(session(server),id)

    /** Emby's suggestions on [server] (首页主推区). */
    suspend fun suggestions(server: String, limit: Int = 12): List<BaseItemDto> = emby.suggestions(session(server), limit).items

    /** [server]'s film recommendations, categories flattened one title each in turn. */
    suspend fun movieRecommendations(server: String): List<BaseItemDto> =
        app.zmby.aggregate.HeroMerge.flatten(emby.movieRecommendations(session(server)).map { it.items })

    /** [server]'s titles like its item [id] (为你推荐). */
    suspend fun similar(server: String, id: String, limit: Int = 12): List<BaseItemDto> = emby.similar(session(server), id, limit).items

    override suspend fun item(server: String, id: String): BaseItemDto = emby.item(session(server), id)

    /** The trailers stored with [id] on [server]. */
    suspend fun localTrailers(server: String, id: String): List<BaseItemDto> = emby.localTrailers(session(server), id)

    /** Where a server trailer plays from, with the server's User-Agent (some proxies check it). */
    fun trailerStream(server: String, trailerId: String): Pair<String, String?> =
        emby.trailerStreamUrl(session(server), trailerId).let { url -> url to agentFor(url) }

    suspend fun playedItems(server: String, start: Int, limit: Int) = emby.playedItems(session(server), start, limit)

    /** [id]'s base fields and ProviderIds only (a series' IDs for the segment databases). */
    suspend fun providerIdsOf(server: String, id: String): BaseItemDto? = emby.providerIdsOf(session(server), listOf(id)).items.firstOrNull()
    override suspend fun seasons(server: String, seriesId: String) = emby.seasons(session(server), seriesId).items

    // ---- aggregation (VersionSource, SearchSource)

    /** One lightweight page per TMDB ID batch. The total tells a truncated answer from a real miss. */
    suspend fun movieCollectionMatches(server: String, ids: List<String>): ItemsResult =
        emby.byProviderIds(session(server), "Movie", ids.map { "tmdb.$it" })

    override suspend fun byProviderIds(server: String, type: String, ids: List<String>): List<BaseItemDto> =
        emby.byProviderIds(session(server), type, ids).items

    override suspend fun identities(server: String, ids: List<String>): List<BaseItemDto> =
        emby.providerIdsOf(session(server), ids).items

    override suspend fun searchType(server: String, term: String, type: String, limit: Int): List<BaseItemDto> =
        emby.searchType(session(server), term, type, limit).items

    override suspend fun episodePage(server: String, seriesId: String, seasonId: String, start: Int, limit: Int): ItemsResult =
        emby.episodes(session(server), seriesId, seasonId, start = start, limit = limit)

    /**
     * Versions listed for display (not for playing): requests for the same item share one answer
     * for [SOURCES_TTL_MS] (performance plan RN ⑦). Playback asks again for fresh stream addresses.
     */
    private val sourcesCache = app.zmby.net.RequestCache<List<Any?>, List<MediaSourceInfo>>(64, { if (it.isEmpty()) 0L else SOURCES_TTL_MS })

    fun invalidateSources(servers: List<String>) {
        sourcesCache.invalidateWhere { it.first() in servers }
    }

    override suspend fun sources(server: String, itemId: String): List<MediaSourceInfo> =
        displaySources(server, itemId, emptyList())

    override suspend fun displaySources(server: String, item: BaseItemDto): List<MediaSourceInfo> =
        displaySources(server, item.id, item.mediaSources)

    private suspend fun displaySources(server: String, itemId: String, fallback: List<MediaSourceInfo>): List<MediaSourceInfo> {
        val s = session(server)
        // The session's line, user and token are part of the key: another login never sees these.
        return sourcesCache.get(listOf(server, s.baseUrl, s.userId, s.accessToken.hashCode(), itemId)) {
            suspend fun info() = emby.playbackInfo(s, itemId, 0, isPlayback = false).mediaSources
            resolveDisplaySources(displaySourceAnswer(info(), fallback)) {
                val detail = emby.resourceItem(s, itemId)
                require(detail.id == itemId) { "片源身份发生变化" }
                displaySourceAnswer(info(), detail.mediaSources)
            }.map { it.forDisplayCache() }
        }
    }

    /** The version picked by hand for a work last time: (server, media source id). */
    private val picked = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun pickedVersion(workKey: String): Pair<String, String>? =
        (picked[workKey] ?: versionPrefs.getString(workKey, null))?.split('|')?.takeIf { it.size == 2 }?.let { it[0] to it[1] }

    fun rememberVersion(workKey: String, server: String, sourceId: String) {
        picked[workKey] = "$server|$sourceId"
        Disk.write { versionPrefs.edit { putString(workKey, "$server|$sourceId") } }
    }

    /** Every episode of a season, page by page: a long anime season has hundreds. */
    suspend fun episodes(server: String, seriesId: String, seasonId: String): List<BaseItemDto> {
        val s = session(server)
        val all = mutableListOf<BaseItemDto>()
        while (true) {
            val page = emby.episodes(s, seriesId, seasonId, start = all.size, limit = EPISODE_PAGE)
            all += page.items
            if (page.items.isEmpty() || all.size >= page.totalRecordCount) return all
        }
    }

    suspend fun nextUp(server: String, seriesId: String) = emby.nextUp(session(server), seriesId).items.firstOrNull()

    private data class NextKey(val session: ServerSession, val item: String)
    private val nextDetails = app.zmby.net.RequestCache<NextKey, BaseItemDto>(4, { 180_000L })

    /** Shared by the end-of-episode warmup and the actual transition. Keep no signed stream URLs. */
    suspend fun nextDetail(server: String, id: String): BaseItemDto = withContext(Dispatchers.IO) {
        val login = session(server)
        nextDetails.get(NextKey(login, id)) {
            val full = emby.item(login, id)
            require(full.id == id)
            full.copy(path = app.zmby.media.displayPath(full.path), mediaSources = full.mediaSources.map { it.forDisplayCache() })
        }
    }

    /** The episode after [episode] in series order (across seasons), on the same server, or null at the end. */
    suspend fun nextEpisode(episode: ServerItem, previous: MediaSourceInfo? = null): BaseItemDto? = withContext(Dispatchers.Default) {
        val seriesId = episode.item.seriesId ?: return@withContext null
        val page = emby.episodes(session(episode.server), seriesId, startItemId = episode.item.id, limit = EPISODE_PAGE)
        if (page.items.any { it.id == episode.item.id }) {
            app.zmby.playback.EpisodeContinuation.next(episode.item, page.items, previous)?.let { return@withContext it }
            if (page.items.size < EPISODE_PAGE) return@withContext null
        }
        // Servers may ignore StartItemId. Paginate rather than treating their first page as the end.
        val all = mutableListOf<BaseItemDto>()
        val seen = HashSet<String>()
        var offset = 0
        while (true) {
            val p = emby.episodes(session(episode.server), seriesId, start = offset, limit = EPISODE_PAGE)
            val fresh = p.items.filter { seen.add(it.id) }
            all += fresh
            offset += p.items.size
            if (fresh.isEmpty() || offset >= p.totalRecordCount) break
        }
        app.zmby.playback.EpisodeContinuation.next(episode.item, all, previous)
    }

    suspend fun setPlayed(server: String, id: String, played: Boolean) = emby.setPlayed(session(server), id, played)
    suspend fun clearResume(server: String, id: String) = emby.clearResume(session(server), id)
    suspend fun setUserData(server: String, id: String, positionTicks: Long?, played: Boolean?) = emby.setUserData(session(server), id, positionTicks, played)

    /** 在看: the films and episodes most recently finished on [server], newest first. */
    suspend fun recentlyPlayed(server: String, limit: Int = 60): List<BaseItemDto> = emby.playedItems(session(server), 0, limit, listFields = true).items

    /** 在看: [ids] (series) with their ProviderIds, Status and artwork, in requests of 50. */
    suspend fun itemsByIds(server: String, ids: List<String>): List<BaseItemDto> =
        ids.distinct().chunked(50).flatMap { emby.itemsByIds(session(server), it).items }

    /** 在看: a whole series' episodes (no media sources), page by page up to [max]. */
    suspend fun seriesEpisodes(server: String, seriesId: String, max: Int = 1000): List<BaseItemDto> {
        val s = session(server)
        val all = mutableListOf<BaseItemDto>()
        while (all.size < max) {
            val page = emby.episodes(s, seriesId, start = all.size, limit = EPISODE_PAGE, withSources = false)
            all += page.items
            if (page.items.isEmpty() || all.size >= page.totalRecordCount) break
        }
        return all
    }
    suspend fun setFavorite(server: String, id: String, favorite: Boolean) = emby.setFavorite(session(server), id, favorite)

    // ---- images

    fun primaryImage(ref: ServerItem, maxHeight: Int = 440): String? {
        if (ref.server == "catalog") return ref.item.imageTags["Primary"]
        val s = registry.session(ref.server) ?: return null
        val item = ref.item
        item.imageTags["Primary"]?.let { return emby.imageUrl(s, item.id, "Primary", it, maxHeight) }
        if (item.seriesId != null && item.seriesPrimaryImageTag != null) {
            return emby.imageUrl(s, item.seriesId, "Primary", item.seriesPrimaryImageTag, maxHeight)
        }
        return null
    }

    /** Landscape artwork for 16:9 cards: episode still, else thumb, else backdrop. */
    fun landscapeImage(ref: ServerItem, maxHeight: Int = 340): String? {
        val s = registry.session(ref.server) ?: return null
        val item = ref.item
        if (item.type == "Episode") item.imageTags["Primary"]?.let { return emby.imageUrl(s, item.id, "Primary", it, maxHeight) }
        item.imageTags["Thumb"]?.let { return emby.imageUrl(s, item.id, "Thumb", it, maxHeight) }
        if (item.parentThumbItemId != null && item.parentThumbImageTag != null) {
            return emby.imageUrl(s, item.parentThumbItemId, "Thumb", item.parentThumbImageTag, maxHeight)
        }
        return backdrop(ref, maxHeight)
    }

    fun backdrop(ref: ServerItem, maxHeight: Int = 1080): String? {
        if (ref.server == "catalog") return ref.item.backdropImageTags.firstOrNull()
        val s = registry.session(ref.server) ?: return null
        val item = ref.item
        item.backdropImageTags.firstOrNull()?.let { return emby.imageUrl(s, item.id, "Backdrop", it, maxHeight) }
        if (item.parentBackdropItemId != null) {
            item.parentBackdropImageTags.firstOrNull()?.let { return emby.imageUrl(s, item.parentBackdropItemId, "Backdrop", it, maxHeight) }
        }
        return null
    }

    /**
     * The title Logo (ui-spec §1.3): the item's own, else its parent's (an episode shows the series
     * logo); null when the server has none and the title is drawn as text.
     */
    fun logo(ref: ServerItem, maxHeight: Int = 340): String? {
        if (ref.server == "catalog") return ref.item.imageTags["Logo"]
        val s = registry.session(ref.server) ?: return null
        val item = ref.item
        item.imageTags["Logo"]?.let { return emby.imageUrl(s, item.id, "Logo", it, maxHeight) }
        if (item.parentLogoItemId != null && item.parentLogoImageTag != null) {
            return emby.imageUrl(s, item.parentLogoItemId, "Logo", item.parentLogoImageTag, maxHeight)
        }
        return null
    }

    /** An image picked by the store's metadata merge ([app.zmby.store.ImageRef]); null once its server is gone. */
    fun imageUrl(ref: app.zmby.store.ImageRef, type: String, maxHeight: Int): String? {
        val s = registry.session(ref.server) ?: return null
        return emby.imageUrl(s, ref.item, type, ref.tag, maxHeight)
    }


    fun itemJson(ref: ServerItem): String {
        val item = ref.item
        val safe = if (registry.session(ref.server)?.let(caps::isMorePlay) == true)
            item.copy(path = app.zmby.media.displayPath(item.path), mediaSources = item.mediaSources.map { it.forDisplayCache() })
        else item
        return emby.json.encodeToString(BaseItemDto.serializer(), safe)
    }

    // ---- pinyin search (aggregation spec): candidates from local titles and pinyin-capable servers only

    private val seen = LinkedHashMap<String, LocalTitle>()

    /** Remembers titles the app has already fetched, as local pinyin candidates; no extra requests. */
    fun note(items: List<ServerItem>) = synchronized(seen) {
        for (ref in items) {
            val it = ref.item
            val title = (if (it.type == "Episode") it.seriesName else it.name)?.takeIf { t -> t.isNotBlank() } ?: continue
            seen.remove(title)
            seen[title] = LocalTitle(title, if (it.type == "Episode") null else it.productionYear)
        }
        while (seen.size > MAX_LOCAL_TITLES) seen.remove(seen.keys.first())
    }

    /** Titles seen this session plus the search history, newest first. */
    fun localTitles(): List<LocalTitle> {
        val recent = synchronized(seen) { seen.values.reversed() }
        return searchHistory().map { LocalTitle(it) } + recent
    }

    @Volatile private var history: List<String>? = null

    fun searchHistory(): List<String> = history
        ?: historyPrefs.getString(KEY_HISTORY, null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty().also { history = it }

    /** Keeps the last 50 searches that contain Chinese (pinyin candidates come from them). */
    fun rememberSearch(term: String) {
        val t = term.trim()
        if (t.isEmpty() || !Pinyin.hasHan(t)) return
        val list = (listOf(t) + searchHistory().filter { it != t }).take(MAX_HISTORY)
        history = list
        Disk.write { historyPrefs.edit { putString(KEY_HISTORY, list.joinToString("\n")) } }
    }

    fun capsOf(server: String): ServerCaps = caps.get(session(server).capsKey)
    fun setStreamProfile(server: String, profile: StreamProfile) {
        caps.update(session(server).capsKey) { it.copy(streamProfile = profile) }
    }
    fun setPinyinOverride(server: String, o: Override) { caps.update(session(server).capsKey) { it.copy(pinyinOverride = o) } }

    /**
     * The servers to ask for candidates, in priority order: in the search source, not cooling down, and
     * whose search understands pinyin. [PinyinCandidates][app.zmby.search.PinyinCandidates] asks the first three.
     */
    /** The servers search asks, in priority order (设置 › 数据来源 › 搜索来源); set by the app. */
    var searchScope: (() -> List<String>)? = null

    fun candidateServers(): List<CandidateServer> = (searchScope?.invoke()?.mapNotNull { registry.get(it) } ?: registry.aggregating)
        .filter { !registry.isCooling(it.id) && caps.get(it.session.capsKey).supportsPinyin }
        .map { status ->
            object : CandidateServer {
                override val key = status.id
                override suspend fun search(term: String, limit: Int) = emby.searchTitles(status.session, term, limit).items
            }
        }

    /**
     * Probes one server's pinyin support once: after login, when its version changes and weekly.
     * Uses a Chinese title from that server's [latest] (already fetched), so it costs one search with Limit=5.
     */
    suspend fun maybeProbePinyin(server: String, latest: List<BaseItemDto>, now: Long = System.currentTimeMillis()) {
        val status = status(server) ?: return
        val s = status.session
        val version = status.version
        val known = caps.get(s.capsKey)
        if (known.pinyinOverride != Override.Auto) return
        val fresh = known.pinyinCheckedAt > 0 && now - known.pinyinCheckedAt < ServerCaps.RECHECK_MS
        if (fresh && (version == null || version == known.version)) return
        // Picking the sample converts titles to pinyin (pinyin4j reads its tables): never on the main thread.
        val result = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { PinyinProbe.probe(latest) { term -> emby.searchTitles(s, term, 5).items } } }
            .onFailure { ZLog.w("Pinyin", "probe of ${status.name} failed: $it") }
            .getOrElse { return }
        caps.update(s.capsKey) { it.copy(pinyin = result, pinyinCheckedAt = now, version = version ?: it.version) }
    }

    companion object {
        const val PAGE = 60
        private const val VIEWS_TTL_MS = 10 * 60_000L
        /** How long listed versions of an item are reused (performance plan RN ⑦). */
        private const val SOURCES_TTL_MS = 2 * 60_000L
        /** A detail page shows a full item fetched this recently without asking (user-confirmed 2026-11-04). */
        const val DETAIL_FRESH_MS = 10 * 60_000L
        /** Entering home measures again only after this long (performance plan RN ②). */
        const val MEASURE_INTERVAL_MS = 10 * 60_000L
        /** Speed tests answered within this are published as one update. */
        private const val MEASURE_BATCH_MS = 1_500L
        private const val TAG = "Library"
        private const val MAX_LOCAL_TITLES = 2000
        private const val MAX_HISTORY = 50
        private const val KEY_HISTORY = "terms"
        private const val EPISODE_PAGE = 100
        private const val KEY_HOME_OFF = "home_off"
        private const val KEY_SEARCH_OFF = "search_off"
        private const val KEY_MIGRATED = "migrated_to_registry"
        private val VIDEO_COLLECTIONS = setOf("movies", "tvshows", "homevideos", "mixed", "boxsets")
    }
}
