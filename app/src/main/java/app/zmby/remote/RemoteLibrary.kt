package app.zmby.remote

import app.zmby.ZmbyApp
import app.zmby.aggregate.Merger
import app.zmby.aggregate.tmdb
import app.zmby.aggregate.ServerVersions
import app.zmby.data.ServerItem
import app.zmby.data.SourceFeature
import app.zmby.emby.BaseItemDto
import app.zmby.emby.discEntries
import app.zmby.emby.sourcesForDisc
import app.zmby.media.*
import app.zmby.playback.DiscEpisode
import app.zmby.playback.WatchThreshold
import app.zmby.playback.TrackChoice
import app.zmby.playback.TrackPreference
import app.zmby.search.PinyinCandidates
import app.zmby.ui.screens.Version
import app.zmby.zidoo.ZidooIntents
import app.zmby.zidoo.ZidooTracks
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.toList
import org.json.JSONArray
import org.json.JSONObject

/** Only TV-issued handles cross the network. Replaced results cannot address a new item by position. */
internal class Options<T> {
    private var next = 0L
    private val values = mutableMapOf<Long, T>()
    fun clear() = values.clear()
    fun add(value: T): Long = (++next).also { values[it] = value }
    operator fun get(id: Long): T = values[id] ?: reject("选项已过期，请重新选择")
}

internal fun JSONObject.term() = getString("term").trim().also {
    require(it.length in 1..100 && it.none(Char::isISOControl))
}

internal fun trackChoice(v: Version, data: JSONObject): TrackChoice {
    val audio = if (data.isNull("audio")) null else data.getInt("audio")
    val sub = if (data.isNull("sub")) null else data.getInt("sub")
    if (audio != null && v.source.audioStreams.none { it.index == audio } ||
        sub != null && sub != ZidooTracks.SUBTITLE_OFF && v.source.subtitleStreams.none { it.index == sub })
        reject("轨道已变化，请重新选择")
    return TrackChoice(audio, sub)
}

internal class RemoteLibrary(private val app: ZmbyApp) {
    private val library = app.library
    private val works = Options<List<ServerItem>>()
    private data class Season(val series: ServerItem, val season: BaseItemDto, val entries: List<ServerItem>? = null)
    private val seasons = Options<List<Season>>()
    private val episodes = Options<EpisodeSlot>()
    private val versions = Options<Version>()
    private var shownEpisode: Int? = null
    private val settings = RemoteSettings(app)

    suspend fun handle(op: String, d: JSONObject): JSONObject = when (op) {
        "search" -> search(d.term())
        "seasons" -> seasons(works[d.getLong("work")])
        "episodes" -> episodes(seasons[d.getLong("season")])
        "versions" -> if (d.has("episode")) {
            val slot = episodes[d.getLong("episode")]
            versions(slot.copies.first(), slot = slot)
        } else versions(works[d.getLong("work")].first())
        "current" -> {
            val active = withContext(Dispatchers.Main) { app.activePlayback }?.takeIf { it.launchedAt == d.getLong("id") }
                ?: reject("播放已切换")
            versions(ServerItem(active.server, active.item), active.prepared.version)
        }
        else -> settings.handle(op, selected(d), d)
    }

    private fun selected(d: JSONObject): Version {
        val v = versions[d.getLong("version")]
        if (app.registry.get(v.server.id)?.takeIf { it.enabled }?.session != v.server.session) reject("来源已变化，请重新选片")
        return v
    }

    suspend fun play(d: JSONObject, launch: suspend (Version, TrackChoice, Int?) -> Unit): JSONObject {
        val v = selected(d)
        launch(v, trackChoice(v, d), shownEpisode)
        return json()
    }

    private suspend fun search(term: String) = coroutineScope {
        val order = app.sources.order(SourceFeature.Search)
        val servers = app.sources.servers(SourceFeature.Search).map { it to (order[it] ?: Int.MAX_VALUE) }
        val candidates = PinyinCandidates(this, { emptyList() }, library::localTitles)
        candidates.onInput(term, fetchRemote = false)
        val snapshot = app.search.search(servers, term).last()
        val merged = Merger.merge(snapshot.hits)
        val groups = merged.works.map { listOf(it.lead) + (it.entries - it.lead) } + merged.unmerged.map { listOf(it) }
        episodes.clear()
        seasons.clear()
        versions.clear()
        works.clear()
        val rows = groups.map { group ->
            val i = group.first().item
            val series = i.type == "Series"
            val kind = if (i.genres.any { it.contains("纪录") || it.equals("Documentary", true) }) "纪录片"
                else if (series) "剧集" else "电影"
            json("work" to works.add(group.map { it.ref }), "title" to titleOf(i), "year" to i.productionYear,
                "kind" to kind, "series" to series, "sources" to group.distinctBy { it.server }.size,
                "count" to group.sumOf { it.item.mediaSources.size }.takeIf { it > 0 })
        }
        json("results" to JSONArray(rows), "returned" to snapshot.returned, "total" to servers.size,
            "suggestions" to JSONArray(candidates.candidates.value.map { it.title }.distinct().take(8)))
    }

    private suspend fun <T, R> partial(inputs: List<T>, fetch: suspend (T) -> List<R>): List<R> = coroutineScope {
        val results = inputs.map { entry ->
            async {
                try { fetch(entry) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
        }.awaitAll().filterNotNull()
        if (results.isEmpty()) reject("来源暂不可用")
        results.flatten()
    }

    private suspend fun seasons(refs: List<ServerItem>): JSONObject {
        val all = partial(refs) { ref ->
            val list = library.seasons(ref.server, ref.item.id)
            if (list.size != 1) list.map { Season(ref, it) } else {
                // A flat Emby season can contain explicitly numbered discs from different seasons.
                val season = list.single()
                val entries = seasonEntries(ref, season)
                entries.groupBy { it.item.seriesDisc?.season ?: season.indexNumber }.map { (number, rows) ->
                    Season(ref, season.copy(indexNumber = number), rows)
                }.ifEmpty { listOf(Season(ref, season, entries)) }
            }
        }
        seasons.clear()
        return json("seasons" to JSONArray(all.sortedBy { it.season.indexNumber ?: Int.MAX_VALUE }
            .groupBy { it.season.indexNumber ?: it }.values.map { group ->
                val s = group.first().season
                json("season" to seasons.add(group), "title" to (s.indexNumber?.let { "第 ${it} 季" } ?: titleOf(s)))
            }))
    }

    private suspend fun seasonEntries(ref: ServerItem, season: BaseItemDto): List<ServerItem> =
        library.episodes(ref.server, ref.item.id, season.id).filter { it.locationType != "Virtual" }.flatMap {
            it.copy(seriesId = ref.item.id, parentIndexNumber = it.parentIndexNumber ?: season.indexNumber).discEntries()
        }.map { item ->
            val disc = item.seriesDisc
            ServerItem(ref.server, if (disc == null) item else item.copy(parentIndexNumber = disc.season, indexNumber = null))
        }

    private suspend fun episodes(group: List<Season>): JSONObject {
        val all = partial(group) { (ref, season, entries) -> entries ?: seasonEntries(ref, season) }
        episodes.clear()
        val rows = serverEpisodeSlots(all).sortedWith(compareBy<EpisodeSlot> {
            it.copies.first().item.seriesDisc?.number ?: Int.MAX_VALUE
        }.thenBy { it.number ?: Int.MAX_VALUE }).groupBy { slot ->
            val ref = slot.copies.first()
            ref.item.seriesDisc ?: slot.number?.let { n ->
                Triple(ref.item.parentIndexNumber, n, ref.item.rangeEnd.takeIf { ref.item.discEpisodes == null })
            } ?: ref.key
        }.values.flatMap { slots ->
            val singles = slots.filter { it.copies.first().item.discEpisodes == null }
            val primary = singles.map { it.copies.first() }
            val ambiguous = primary.mapNotNull { it.item.tmdb() }.distinct().size > 1 ||
                primary.distinctBy { it.server }.size != primary.size
            (if (ambiguous) slots else slots.take(1)).map { slot ->
                val item = slot.copies.first().item
                val projected = item.discEpisodes != null
                val label = if (projected) slot.number.toString() else item.seriesDisc?.label ?: item.episodeNumbers ?: titleOf(item)
                json("episode" to episodes.add(slot), "disc" to (item.seriesDisc != null),
                    "range" to (!projected && item.rangeEnd != null), "title" to if (ambiguous) "$label · ${titleOf(item)}" else label)
            }
        }
        return json("episodes" to JSONArray(rows))
    }

    private suspend fun versions(ref: ServerItem, current: app.zmby.emby.MediaSourceInfo? = null, slot: EpisodeSlot? = null): JSONObject = coroutineScope {
        val server = app.registry.get(ref.server)?.takeIf { it.enabled } ?: reject("来源已停用")
        val item = if (current != null) ref.item else library.item(ref.server, ref.item.id).withEpisodeNumbersFrom(ref.item)
        require(item.isPlayable && item.id == ref.item.id)
        val own = async {
            if (current != null) listOf(current)
            else partialOrEmpty { item.sourcesForDisc(library.displaySources(ref.server, item)) }
        }
        val others = app.sources.servers(SourceFeature.Aggregate) - ref.server
        val found = when {
            current != null || others.isEmpty() -> emptyList()
            item.type == "Movie" -> app.versions.movie(others, item).toList()
            item.seriesId != null && (item.seriesDisc != null || item.type == "Episode" && item.indexNumber != null) -> partialOrEmpty {
                app.versions.episode(others, item, library.item(ref.server, item.seriesId)).toList()
            }
            else -> emptyList()
        }
        val extra = slot?.copies.orEmpty().drop(1)
        val discs = if (extra.isEmpty()) emptyList() else partialOrEmpty {
            partial(extra) { disc ->
                val status = app.registry.get(disc.server)?.takeIf { it.enabled } ?: return@partial emptyList()
                val full = library.item(disc.server, disc.item.id).withEpisodeNumbersFrom(disc.item)
                require(full.id == disc.item.id && full.parentIndexNumber == disc.item.parentIndexNumber &&
                    full.indexNumber == disc.item.indexNumber && full.rangeEnd == disc.item.rangeEnd)
                library.displaySources(disc.server, full).map { Version(status, full, it) }
            }
        }
        val all = discs + own.await().map { Version(server, item, it) } + found.filterIsInstance<ServerVersions.Found>().flatMap { hit ->
            val origin = app.registry.get(hit.server) ?: return@flatMap emptyList()
            if (!origin.enabled || (item.seriesDisc == null && item.tmdb() != null && hit.item.tmdb() != null && item.tmdb() != hit.item.tmdb()))
                return@flatMap emptyList()
            hit.sources.map { Version(origin, hit.item, it) }
        }
        versions.clear()
        shownEpisode = slot?.number
        val rows = all.filterNot { it.source.loadingResource }.distinctBy { it.key }.map { describe(it) }
        if (rows.isEmpty()) reject("没有可用版本，请稍后重试")
        val title = if (slot != null && item.discEpisodes != null)
            listOfNotNull(item.seriesName, "第 ${item.parentIndexNumber} 季 · 第 ${slot.number} 集").joinToString(" ")
        else item.displayTitle
        json("title" to title, "versions" to JSONArray(rows))
    }

    private suspend fun <T> partialOrEmpty(block: suspend () -> List<T>): List<T> =
        try { block() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }

    private fun describe(v: Version): JSONObject {
        val source = v.source
        val player = ZidooIntents.installedPlayer(app)
        val prefs = app.settings
        val chosen = TrackPreference.choose(source, app.playbackMemory.tracksFor(v.ref, source) ?: TrackChoice(),
            prefs.audioLanguage.value, prefs.subtitleLanguage.value, v.item.originalLanguage, prefs.preferStyledSubtitles.value)
        val audio = audioRows(source)
        val subs = subtitleRows(source).filter { row ->
            !row.isExternal || player?.supportsExternal(source.subtitleStreams.first { it.index == row.embyIndex }.codec) != false
        }
        fun rows(list: List<TrackRow>) = JSONArray(list.map { json("id" to it.embyIndex, "title" to it.language, "detail" to it.format) })
        val key = DiscEpisode.of(v.server.id, v.item.copy(mediaSources = listOf(source)), shownEpisode)
        val record = key?.let { app.discProgress.records.value[it] }
        val remaining = record?.takeIf { it.sourceId == source.id && it.positionMs > 0 && !it.played &&
            !WatchThreshold.isWatched(it.positionMs, it.durationMs, prefs.watchedPercent.value) }?.let { remainingLabel(it.display()) }
        val quality = listOfNotNull(resolutionLabel(source) ?: source.container?.uppercase(), hdrBadge(source.videoStream))
        return json("version" to versions.add(v), "remaining" to remaining, "server" to v.server.name, "size" to formatSize(source.size),
            "quality" to quality.joinToString(" · ").ifBlank { "版本" }, "badges" to (versionBadges(source).filterNot { it in quality } +
                listOfNotNull(v.item.rangeEnd?.let { "含第 ${v.item.episodeNumbers} 集" })).joinToString(" · "),
            "audios" to rows(audio), "subs" to rows(subs),
            "audio" to ((chosen.audio ?: source.defaultAudioStreamIndex)?.takeIf { id -> audio.any { it.embyIndex == id } }
                ?: audio.firstOrNull { it.tag == "默认" }?.embyIndex ?: audio.firstOrNull()?.embyIndex),
            "sub" to ((chosen.subtitle ?: source.defaultSubtitleStreamIndex)?.takeIf { id -> subs.any { it.embyIndex == id } }
                ?: ZidooTracks.SUBTITLE_OFF.takeIf { subs.isNotEmpty() }),
            "off" to ZidooTracks.SUBTITLE_OFF)
    }
}
