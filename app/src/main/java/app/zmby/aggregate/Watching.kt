package app.zmby.aggregate

import app.zmby.catalog.episodeProviderId
import app.zmby.data.ServerItem
import app.zmby.emby.BaseItemDto
import app.zmby.playback.DiscProgress
import app.zmby.store.EpisodeMappingRule
import kotlinx.serialization.Serializable

/** A season and episode number, after the local season mapping. */
@Serializable
data class Slot(val season: Int, val episode: Int, val end: Int? = null) : Comparable<Slot> {
    val numbers: String get() = app.zmby.emby.episodeNumbers(episode, end)
    override fun compareTo(other: Slot): Int = compareValuesBy(this, other, Slot::season, Slot::episode, Slot::end)
}

/**
 * One 观看记录来源 server's lists as the store holds them (ui-spec §2.18 数据与智能合并):
 * Resume, NextUp and recently played films and episodes, plus the series those episodes belong to
 * (ProviderIds and Status, for identity) and, for series being watched, their episode lists.
 */
data class WatchSource(
    val server: String,
    val order: Int,
    val resume: List<BaseItemDto> = emptyList(),
    val nextUp: List<BaseItemDto> = emptyList(),
    val played: List<BaseItemDto> = emptyList(),
    val series: Map<String, BaseItemDto> = emptyMap(),
    val episodes: Map<String, List<BaseItemDto>> = emptyMap(),
    val discProgress: List<DiscProgress> = emptyList(),
)

enum class WatchState {
    /** Stopped part-way: 「继续」 that episode or film. */
    Resume,
    /** Finished an episode: 「下一集」 the one after it. */
    Next,
    /** The next episode has not aired, or no server has it: 「等待更新」. */
    Waiting,
}

/** 剧集整体进度: [season] null for the whole series; [segments] per episode (0–1 filled) up to 30 episodes. */
@Serializable
data class EpisodeBar(val season: Int?, val total: Int, val watched: Int, val fraction: Float, val segments: List<Float>?)

/**
 * One work in 在看. [target] is what OK plays (null while waiting with nothing to play) on the
 * server holding the current progress; [alternates] are the same episode or film on other
 * servers. [resumePoints] are the part-watched records 移除 clears, each on its own server.
 */
@Serializable
data class WatchCard(
    val key: String,
    val series: Boolean,
    val state: WatchState,
    val target: ServerItem?,
    val shown: ServerItem,
    val startMs: Long,
    val progress: Float,
    val lastActivity: Long?,
    val server: String,
    val servers: List<String>,
    val alternates: List<ServerItem>,
    val resumePoints: List<ServerItem>,
    val slot: Slot?,
    val airDate: String?,
    val bar: EpisodeBar?,
    val discProgress: DiscProgress? = null,
) {
    /** Nothing part-watched to clear: 移除 hides it on this box until the work is played again. */
    val nextUpOnly: Boolean get() = resumePoints.isEmpty()
}

/**
 * 在看 across servers (ui-spec §2.18), pure so it can be tested and run off the main thread:
 * one card per work. Films merge on TMDB / IMDb, series on their own external IDs, episodes on
 * series identity plus season and episode (after local season mappings); any conflicting ID keeps
 * the works apart — two cards are better than a hidden resume point. The newest activity on any
 * server decides between 继续 and 下一集; ties and missing times take the later episode.
 */
object WatchingMerge {
    private enum class Kind { Progress, Finished, Hint }

    private class Event(val server: String, val order: Int, val item: BaseItemDto, val kind: Kind, val time: Long?, val slot: Slot?, val fromDirectory: Boolean = false, val disc: DiscProgress? = null) {
        val ref get() = ServerItem(server, item)
        val positionMs get() = item.resumeMs
    }

    /** A film (or an episode without usable numbers) or a series on one server. */
    private data class Node(val server: String, val id: String, val series: Boolean)

    /** Nodes taken as one work; [apart] when kept on its own after a conflict (keyed by the item, not the shared ID). */
    private class Group(val nodes: List<Node>, val apart: Boolean = false) {
        fun split() = nodes.map { Group(listOf(it), apart = true) }
    }

    /** Newest first; equal or missing times: the later episode, finished over part-watched, further in, higher priority. */
    private val newest: Comparator<Event> = compareBy<Event, Long?>(nullsFirst()) { it.time }
        .thenBy(nullsFirst()) { it.slot }
        .thenBy { it.kind == Kind.Finished }
        .thenBy { it.positionMs }
        .thenByDescending { it.order }

    /** A confirmed film or episode has one local position across all its playable copies. */
    fun latestPlayback(copies: List<ServerItem>, order: Map<String, Int>): app.zmby.emby.UserItemData? =
        copies.mapNotNull { ref ->
            val priority = order[ref.server] ?: return@mapNotNull null
            val data = ref.item.userData ?: return@mapNotNull null
            val kind = when {
                data.played -> Kind.Finished
                data.playbackPositionTicks > 0 -> Kind.Progress
                else -> return@mapNotNull null
            }
            Event(ref.server, priority, ref.item, kind, time(data.lastPlayedDate), slot = null)
        }.maxWithOrNull(newest)?.item?.userData

    /** A catalogue slot may map to differently numbered episodes. Only its actual target and alternates identify that slot. */
    fun resumeFor(cards: List<WatchCard>, confirmed: List<ServerItem>): ServerItem? {
        val keys = confirmed.mapTo(hashSetOf()) { it.key }
        return cards.firstNotNullOfOrNull { card ->
            if (card.discProgress != null) return@firstNotNullOfOrNull null
            val target = card.target ?: return@firstNotNullOfOrNull null
            target.takeIf { card.state == WatchState.Resume && (target.key in keys || card.alternates.any { it.key in keys } ||
                (!card.series && !card.key.startsWith("item:") && confirmed.any { MetadataIdentity.same(it.item, target.item) } &&
                    confirmed.none { MetadataIdentity.conflicts(it.item, target.item) })) }
        }
    }

    fun merge(
        sources: List<WatchSource>,
        rules: List<EpisodeMappingRule> = emptyList(),
        hidden: Map<String, Long> = emptyMap(),
        includeNext: Boolean = true,
        now: Long = System.currentTimeMillis(),
    ): List<WatchCard> {
        val orderOf = sources.associate { it.server to it.order }
        val ids = HashMap<Node, Map<String, String>>()
        val events = HashMap<Node, MutableList<Event>>()

        fun seriesIds(source: WatchSource, seriesId: String): Map<String, String> =
            source.series[seriesId]?.let(::externalIds).orEmpty()

        fun slotOf(source: WatchSource, item: BaseItemDto): Slot? {
            val s = item.parentIndexNumber ?: return null
            val e = item.indexNumber ?: return null
            val seriesId = item.seriesId ?: return null
            val work = seriesIds(source, seriesId)["tmdb"]?.let { "tmdb:tv:$it" }
            val ref = ServerItem(source.server, item)
            val rule = rules.firstOrNull { work != null && it.applies(work, ref) } ?: return Slot(s, e, item.rangeEnd)
            // A file-specific mapping has no local slot here. Keep the file as an exact playback target.
            if (rule.itemId != null) return null
            return Slot(rule.targetSeason, e + rule.offset, item.rangeEnd?.plus(rule.offset))
        }

        // The server's one Played flag cannot identify which playlist was watched.
        val localDiscs = sources.flatMap { it.discProgress }.groupBy { it.key.server to it.key.itemId }
        fun add(source: WatchSource, item: BaseItemDto, kind: Kind, fromDirectory: Boolean = false, disc: DiscProgress? = null) {
            val physical = disc == null && localDiscs[source.server to item.id]?.any { record ->
                val key = record.key
                (item.parentIndexNumber == null || item.parentIndexNumber == key.season) &&
                    (item.indexNumber == null || item.indexNumber == key.first) && (item.rangeEnd == null || item.rangeEnd == key.last)
            } == true
            if (physical && !fromDirectory) return
            val type = item.type
            if (type == "Series" || type == "Season" || item.isFolder || item.seriesDisc != null) return
            val seriesId = item.seriesId?.takeIf { type == "Episode" }
            val slot = if (seriesId != null) slotOf(source, item) else null
            val node = if (seriesId != null) Node(source.server, seriesId, series = true) else Node(source.server, item.id, series = false)
            if (node !in ids) ids[node] = if (node.series) seriesIds(source, seriesId!!) else if (type == "Movie") externalIds(item) else emptyMap()
            events.getOrPut(node) { mutableListOf() } += Event(source.server, source.order, item, if (physical) Kind.Hint else kind,
                time(item.userData?.lastPlayedDate), slot, fromDirectory, disc)
        }

        for (source in sources) {
            for (record in source.discProgress) {
                if (record.key.server != source.server || record.seriesId == null) continue
                if (record.positionMs > 0 || record.played)
                    add(source, record.display(), if (record.played) Kind.Finished else Kind.Progress, disc = record)
            }
            source.resume.filter { (it.userData?.playbackPositionTicks ?: 0) > 0 && it.userData?.played != true }.forEach { add(source, it, Kind.Progress) }
            source.played.filter { it.userData?.played == true }.forEach { add(source, it, Kind.Finished) }
            source.nextUp.forEach { add(source, it, Kind.Hint) }
        }
        // Episode lists only add to series already being watched on that server.
        for (source in sources) {
            for ((seriesId, list) in source.episodes) {
                if (Node(source.server, seriesId, true) !in events) continue
                for (ep in list) {
                    when {
                        ep.userData?.played == true -> add(source, ep, Kind.Finished, fromDirectory = true)
                        (ep.userData?.playbackPositionTicks ?: 0) > 0 -> add(source, ep, Kind.Progress, fromDirectory = true)
                        else -> add(source, ep, Kind.Hint, fromDirectory = true)
                    }
                }
            }
        }

        val groups = group(ids.keys.toList(), ids, orderOf)
        val cards = groups.mapNotNull { group ->
            val g = group.nodes
            val key = groupKey(group, ids)
            val raw = g.flatMap { events[it].orEmpty() }
            val all = dedupe(raw)
            val series = g.filter { it.series }.mapNotNull { n -> sources.firstOrNull { it.server == n.server }?.series?.get(n.id) }
            if (!g.first().series) return@mapNotNull filmCard(key, all, orderOf)
            // A contradictory episode number cannot invalidate a confirmed *series* identity.
            // Use the most recently watched copy's timeline when numbering differs. Alt-play
            // and the progress bar must then come from that timeline alone.
            val showIds = g.flatMap { ids[it].orEmpty().entries }.associate { it.key to it.value }
            if (all.none { !it.fromDirectory && it.kind != Kind.Finished }) return@mapNotNull null
            val owner = if (g.size > 1 && episodesConflict(all, showIds)) {
                (all.filter { it.kind != Kind.Hint }.maxWithOrNull(newest) ?: all.maxWith(newest)).server
            } else null
            val timeline = if (owner == null) all else all.filter { it.server == owner }
            val directory = raw.asSequence().filter { it.fromDirectory && (owner == null || it.server == owner) }
                .mapNotNull { it.slot }.toSortedSet()
            // A local episode can fill exactly one segment of the real season directory.
            if (directory.isNotEmpty()) directory.addAll(timeline.filter { it.disc != null }.mapNotNull { it.slot })
            val card = seriesCard(key, timeline, directory, series, orderOf, now) ?: return@mapNotNull null
            if (owner == null) card else card.copy(
                servers = servers(all, orderOf),
                resumePoints = if (card.discProgress != null) emptyList() else all.filter { it.kind == Kind.Progress && it.disc == null }.map { it.ref }.distinctBy { it.key },
            )
        }
        return cards
            .filter { c -> includeNext || c.state == WatchState.Resume }
            .filter { c -> hidden[c.key]?.let { at -> (c.lastActivity ?: Long.MIN_VALUE) > at } ?: true }
            .sortedWith(
                compareByDescending<WatchCard> { it.lastActivity }
                    .thenBy { it.state == WatchState.Waiting }
                    .thenBy { it.shown.item.displayTitle }
                    .thenBy { it.key },
            )
    }

    private fun filmCard(key: String, all: List<Event>, orderOf: Map<String, Int>): WatchCard? {
        val latest = all.filter { it.kind != Kind.Hint }.maxWithOrNull(newest) ?: return null
        if (latest.kind != Kind.Progress) return null
        val progress = all.filter { it.kind == Kind.Progress && !it.fromDirectory }
        return WatchCard(
            key = key, series = false, state = WatchState.Resume, target = latest.ref, shown = latest.ref,
            startMs = latest.positionMs, progress = fraction(latest.item), lastActivity = latest.time, server = latest.server,
            servers = servers(all, orderOf),
            alternates = all.filter { it.server != latest.server }.sortedBy { it.order }.distinctBy { it.server }.map { it.ref },
            resumePoints = progress.map { it.ref }.distinctBy { it.key },
            slot = null, airDate = null, bar = null,
        )
    }

    private fun seriesCard(key: String, all: List<Event>, directory: java.util.SortedSet<Slot>, series: List<BaseItemDto>, orderOf: Map<String, Int>, now: Long): WatchCard? {
        val fromLists = all.filter { !it.fromDirectory }
        val latest = all.filter { it.kind != Kind.Hint }.maxWithOrNull(newest)
        val watched = all.filter { it.kind == Kind.Finished }.mapNotNull { it.slot }.toSet()
        val resumePoints = all.filter { it.kind == Kind.Progress && it.disc == null }.map { it.ref }.distinctBy { it.key }
        val servers = servers(all, orderOf)
        val preferred = latest?.server
        val activity = listOfNotNull(latest?.time, fromLists.mapNotNull { it.time }.maxOrNull(),
            series.mapNotNull { time(it.userData?.lastPlayedDate) }.maxOrNull()).maxOrNull()

        fun resourceAt(slot: Slot): List<Event> = all.filter { it.disc == null && it.slot == slot && it.item.locationType != "Virtual" }
            .sortedWith(compareBy<Event> { it.server != preferred }.thenBy { it.order })
            .distinctBy { it.server }

        fun card(state: WatchState, current: Event, slot: Slot?, startMs: Long, progress: Float, airDate: String? = null, target: ServerItem? = current.ref): WatchCard {
            val others = slot?.takeIf { current.disc == null }?.let { s -> resourceAt(s).filter { it.server != target?.server }.map { it.ref } }.orEmpty()
            return WatchCard(
                key = key, series = true, state = state, target = target, shown = current.ref, startMs = startMs, progress = progress,
                lastActivity = activity, server = preferred ?: current.server, servers = servers, alternates = others,
                resumePoints = if (current.disc == null) resumePoints else emptyList(), slot = slot, airDate = airDate,
                discProgress = current.disc?.takeIf { state == WatchState.Resume },
                bar = bar(directory, watched, slot, if (state == WatchState.Resume) progress else 0f),
            )
        }

        if (latest != null && latest.kind == Kind.Progress) {
            return card(WatchState.Resume, latest, latest.slot, latest.positionMs, fraction(latest.item))
        }
        // Without the last episode's number, only that server's own NextUp identifies a successor.
        if (latest != null && latest.slot == null || latest == null && fromLists.none { it.slot != null }) {
            val hint = fromLists.filter { it.kind == Kind.Hint && (latest == null || it.server == latest.server) }.maxWithOrNull(newest)
            val shown = hint ?: latest ?: return null
            val available = hint != null && hint.item.locationType != "Virtual" && (time(hint.item.premiereDate) ?: 0L) <= now
            return card(if (available) WatchState.Next else WatchState.Waiting, shown, null, 0, 0f,
                airDate = hint?.item?.premiereDate, target = hint?.ref?.takeIf { available })
        }
        val after = latest?.slot
        fun follows(slot: Slot): Boolean = after == null || slot.season > after.season ||
            slot.season == after.season && slot.episode > (after.end ?: after.episode)
        val hints = all.filter { it.kind == Kind.Hint && !it.fromDirectory }.mapNotNull { it.slot }
        val candidates = (hints + listOfNotNull(directory.firstOrNull { follows(it) && it !in watched }))
            .filter { follows(it) && it !in watched }
        val next = candidates.maxOrNull()
        if (next == null) {
            val shown = latest ?: return null
            val allSeen = directory.isNotEmpty() && directory.all { it in watched }
            if (allSeen && series.none { it.status.equals("Continuing", ignoreCase = true) }) return null
            return card(WatchState.Waiting, shown, null, 0, 0f, target = null)
        }
        val resource = resourceAt(next).firstOrNull()
        if (resource == null) {
            val virtual = all.firstOrNull { it.slot == next }
            return card(WatchState.Waiting, virtual ?: latest!!, next, 0, 0f, airDate = virtual?.item?.premiereDate, target = null)
        }
        val airs = resource.item.premiereDate?.let(::time)
        if (airs != null && airs > now) return card(WatchState.Waiting, resource, next, 0, 0f, airDate = resource.item.premiereDate, target = null)
        return card(WatchState.Next, resource, next, 0, 0f)
    }

    /** One season's bar when the series has several, the whole series when it has one; specials (season 0) aside. */
    private fun bar(directory: Set<Slot>, watched: Set<Slot>, current: Slot?, partial: Float): EpisodeBar? {
        val regular = directory.filter { it.season > 0 }
        val seasons = regular.map { it.season }.toSet()
        val season = if (seasons.size > 1) current?.season?.takeIf { it in seasons } else null
        if (seasons.size > 1 && season == null) return null
        val scope = regular.filter { season == null || it.season == season }.sorted()
        if (scope.isEmpty()) return null
        if (scope.any { it.end != null }) {
            // Count each episode once even if single files and overlapping discs coexist. A disc's
            // partial position cannot be split between episodes. Bound work on malformed ranges.
            if (scope.sumOf { (it.end ?: it.episode).toLong() - it.episode + 1 } > 20_000L) return null
            val fills = mutableMapOf<Slot, Float>()
            for (slot in scope) {
                val fill = if (slot == current && partial > 0f) partial else if (slot in watched) 1f else 0f
                for (number in slot.episode..(slot.end ?: slot.episode)) {
                    val key = Slot(slot.season, number)
                    fills[key] = maxOf(fills[key] ?: 0f, fill)
                }
            }
            val segments = if (fills.size <= 30 && partial == 0f) fills.toSortedMap().values.toList() else null
            return EpisodeBar(season, fills.size, fills.values.count { it == 1f }, fills.values.average().toFloat(), segments)
        }
        val seen = scope.count { it in watched && !(it == current && partial > 0f) }
        val fills = scope.map { s -> if (s == current && partial > 0f) partial else if (s in watched) 1f else 0f }
        return EpisodeBar(season, scope.size, seen, fills.sum() / scope.size, fills.takeIf { scope.size <= 30 })
    }

    /** The same record listed twice (Resume and the episode list): the newer copy. */
    private fun dedupe(events: List<Event>): List<Event> =
        events.groupBy { Triple(it.server, it.disc?.key ?: it.item.id, it.kind) }.values.map { same ->
            // Played lists come without images; the episode list's copy has them.
            same.sortedWith(compareBy<Event> { it.fromDirectory != (it.kind == Kind.Finished) }).maxWith(compareBy(nullsFirst()) { it.time })
        }

    private fun servers(all: List<Event>, orderOf: Map<String, Int>) = all.map { it.server }.distinct().sortedBy { orderOf[it] ?: Int.MAX_VALUE }

    /**
     * Works sharing an external ID become one group, unless any two of them disagree on a provider
     * (e.g. same IMDb, different TMDB): then every member stays on its own.
     */
    private fun group(nodes: List<Node>, ids: Map<Node, Map<String, String>>, orderOf: Map<String, Int>): List<Group> {
        val parent = HashMap<Node, Node>()
        fun find(n: Node): Node { var x = n; while (parent[x] != null && parent[x] != x) x = parent[x]!!; return x }
        val byId = HashMap<Triple<Boolean, String, String>, Node>()
        for (n in nodes.sortedBy { orderOf[it.server] ?: Int.MAX_VALUE }) {
            parent[n] = n
            for ((provider, value) in ids[n].orEmpty()) {
                val k = Triple(n.series, provider, value)
                val other = byId[k]
                if (other == null) byId[k] = n else parent[find(n)] = find(other)
            }
        }
        return nodes.groupBy(::find).values.flatMap { g ->
            val conflict = g.size > 1 && g.flatMap { ids[it].orEmpty().entries }.groupBy({ it.key }, { it.value }).values.any { it.toSet().size > 1 }
            val sorted = g.sortedBy { orderOf[it.server] ?: Int.MAX_VALUE }
            if (conflict) Group(sorted).split() else listOf(Group(sorted))
        }
    }

    /** Two servers' episodes at the same number with different episode IDs: the numbering is not shared. */
    private fun episodesConflict(events: List<Event>, showIds: Map<String, String>): Boolean =
        events.filter { it.slot != null }.groupBy { it.slot }.values.any { same ->
            same.map { it.server }.distinct().size > 1 && listOf("tmdb", "imdb", "tvdb").any { p ->
                same.mapNotNull { e -> episodeProviderId(e.item, p)?.lowercase()?.takeUnless { it == showIds[p] }?.let { e.server to it } }.distinct()
                    .groupBy({ it.second }, { it.first }).size > 1
            }
        }

    /** The work's key (as the local store keys works), or the item's own when it was kept apart or has no IDs. */
    private fun groupKey(g: Group, ids: Map<Node, Map<String, String>>): String {
        val kind = if (g.nodes.first().series) "series" else "movie"
        val all = g.nodes.flatMap { ids[it].orEmpty().entries }.associate { it.key to it.value }
        if (!g.apart) for (p in listOf("tmdb", "imdb", "tvdb")) all[p]?.let { return "$kind:$p:$it" }
        val first = g.nodes.first()
        return "item:${first.server}:${first.id}"
    }

    /** TMDB, IMDb and TVDB of a film or series, without the junk values some servers send. */
    private fun externalIds(item: BaseItemDto): Map<String, String> =
        listOf("tmdb", "imdb", "tvdb").mapNotNull { p -> episodeProviderId(item, p)?.lowercase()?.let { p to it } }.toMap()

    private fun fraction(item: BaseItemDto): Float {
        val runtime = item.runtimeMs ?: return ((item.userData?.playedPercentage ?: 0.0) / 100).toFloat().coerceIn(0f, 1f)
        return if (runtime <= 0) 0f else (item.resumeMs.toFloat() / runtime).coerceIn(0f, 1f)
    }

    fun time(value: String?): Long? = app.zmby.emby.embyTime(value)
}
