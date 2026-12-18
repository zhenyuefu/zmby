package app.zmby.remote

import app.zmby.ZmbyApp
import app.zmby.danmu.*
import app.zmby.data.SegmentProvider
import app.zmby.emby.ticksToMs
import app.zmby.segments.*
import app.zmby.ui.screens.Version
import app.zmby.ui.screens.editorPlan
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private val editable = listOf(SegmentKind.Intro, SegmentKind.Credits)
private val Version.duration get() = source.runTimeTicks?.let(::ticksToMs) ?: item.runtimeMs

internal fun ManualMarks.edit(kind: SegmentKind, source: String, time: Long, duration: Long?): ManualMarks =
    when (source) {
        "auto" -> withSource(kind, null)
        "manual" -> {
            if (time <= 0 || (duration != null && (time >= duration ||
                    kind == SegmentKind.Credits && !SegmentRules.validEnding(time, duration))))
                reject("请核对${kind.label}时间，片尾需在影片后半段")
            withTime(kind, time)
        }
        else -> withSource(kind, SegmentProvider.entries.singleOrNull { it != SegmentProvider.Local && it.key == source }
            ?: reject("无效来源"))
    }

internal class RemoteSettings(private val app: ZmbyApp) {
    private data class Pick(val version: Version, val endpoint: DanmuEndpoint, val selection: DanmuSelection)
    private val options = Options<Pick>()

    suspend fun handle(op: String, v: Version, data: JSONObject): JSONObject = when (op) {
        "marks" -> marks(v)
        "saveMarks" -> saveMarks(v, data)
        "danmu", "findDanmu", "saveDanmu" -> danmu(op, v, data)
        else -> reject("无效操作")
    }

    private suspend fun danmu(op: String, v: Version, data: JSONObject): JSONObject {
        val endpoint = app.danmuEndpoint()
        val key = v.ref.key
        val repo = app.danmu
        val on = app.settings.danmu
        val state = json("enabled" to on.value, "available" to endpoint.enabled)
        if (op == "saveDanmu" && !data.has("pick")) {
            on.set(data.getBoolean("enabled"))
            return json()
        }
        if (!endpoint.enabled) {
            if (op != "danmu") reject("弹幕来源已停用")
            return state
        }
        val query = app.danmuQueries.query(v.server.id, v.item) ?: reject("缺少弹幕匹配信息")
        when (op) {
            "saveDanmu" -> {
                val id = data.getLong("pick")
                val enabled = data.getBoolean("enabled")
                if (id == 0L) repo.reset(endpoint, key, query)
                else {
                    val pick = options[id]
                    if (pick.version !== v || endpoint != pick.endpoint) reject("弹幕来源已变化，请重新搜索")
                    val saved = repo.saveChoice(endpoint, key, query, pick.selection, followSeason = !query.movie)
                    state.put("season", saved.season)
                }
                on.set(enabled)
            }
            "findDanmu" -> {
                val results = repo.search(endpoint, data.term())
                options.clear()
                val grouped = results.groupBy {
                    val t = it.target
                    listOf(t.animeId, t.animeTitle, t.type, DanmuSeasonChoice.sourceTag(t))
                }
                state.put("groups", JSONArray(grouped.values.map { matches ->
                    val first = matches.first().target
                    val episodes = matches.sortedBy { DanmuMatch.episodeNumber(it.target.episodeTitle) ?: Int.MAX_VALUE }
                    json("title" to listOfNotNull(DanmuSeasonChoice.sourceTag(first), first.animeTitle).joinToString(" · "),
                        "options" to JSONArray(episodes.map {
                            json("pick" to options.add(Pick(v, endpoint, it)), "episode" to it.target.episodeTitle,
                                "number" to DanmuMatch.episodeNumber(it.target.episodeTitle))
                        }))
                }))
            }
            else -> {
                state.put("term", query.names.firstOrNull()).put("number", query.episode)
                try {
                    val selected = repo.current(endpoint, key, query, app.danmuQueries::enrich)
                    state.put("manual", selected?.manual == true).put("label", selected?.target?.label)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { state.put("warning", "匹配不可用或分集不明确，请重新选择") }
            }
        }
        return state
    }

    private suspend fun marks(v: Version): JSONObject {
        val key = app.workKeyOf(v.server.id, v.item)
        val lookup = app.segmentLookup(v.server.id, v.item, v.source)
        val saved = app.segments.manual(key)
        val auto = editorPlan(lookup, ManualMarks(), v.duration)
        val result = json("duration" to v.duration, "last" to (app.segments.lastStop(key) ?: v.item.resumeMs),
            "seasonable" to (SegmentRepository.seasonKey(key) != null),
            "local" to (SegmentProvider.Local in lookup.answers), "danmu" to app.settings.danmu.value)
        for (kind in editable) {
            fun Segment.time() = if (kind.atStart) endMs else startMs
            fun choice(m: ManualMarks) = when {
                m.time(kind) != null -> "manual"
                else -> m.sources[kind]?.key ?: "auto"
            }
            val sources = lookup.answers.filterKeys { it != SegmentProvider.Local }.mapNotNull { (p, list) ->
                val segment = list.firstOrNull { it.kind == kind } ?: return@mapNotNull null
                json("id" to p.key, "title" to if (p == SegmentProvider.Emby) "服务器章节" else p.label,
                    "time" to segment.time(), "start" to segment.startMs, "end" to (segment.endMs ?: v.duration))
            }
            result.put(kind.key, json("sources" to JSONArray(sources), "auto" to auto[kind]?.second?.time(),
                "time" to lookup.plan[kind]?.second?.time(), "choice" to choice(saved.episode),
                "season" to choice(saved.season), "seasonTime" to saved.season.time(kind)))
        }
        return result
    }

    private suspend fun saveMarks(v: Version, data: JSONObject): JSONObject {
        val work = app.workKeyOf(v.server.id, v.item)
        // Write the season key directly so this episode's explicit overrides also survive.
        val key = if (data.getBoolean("season")) SegmentRepository.seasonKey(work) ?: reject("本集没有季信息") else work
        var draft = app.segments.manual(key).episode
        for (kind in editable) {
            val edit = data.optJSONObject(kind.key) ?: continue
            draft = draft.edit(kind, edit.getString("choice"), edit.optLong("time"), v.duration)
        }
        if ((draft.introEndMs ?: 0) >= (draft.creditsStartMs ?: Long.MAX_VALUE)) reject("片尾应晚于片头")
        app.segments.saveManual(key, draft)
        return json()
    }
}
