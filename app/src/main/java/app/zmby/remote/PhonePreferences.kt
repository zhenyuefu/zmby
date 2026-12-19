package app.zmby.remote

import app.zmby.ZmbyApp
import app.zmby.catalog.CatalogChart
import app.zmby.data.*
import app.zmby.data.Override
import app.zmby.emby.UaMode
import app.zmby.log.ZLog
import app.zmby.net.ProxyAddress
import app.zmby.net.ProxyApi
import app.zmby.net.ProxyKind
import app.zmby.playback.TrackPreference
import app.zmby.segments.SkipMode
import app.zmby.ui.screens.inputTarget
import org.json.JSONArray
import org.json.JSONObject

/** A positive list shared by rendering and validation. Never serialize Settings or a ServerConfig. */
internal class PhonePreferences(private val app: ZmbyApp, private val checkActive: () -> Unit) {
    private val settings get() = app.settings
    private val registry get() = app.registry
    private val library get() = app.library

    private class Setting(val view: JSONObject, val save: suspend (String) -> Unit)
    private fun rows() = buildList {
        var group = "播放与版本"
        fun row(key: String, label: String, value: Any, type: String, options: List<Pair<String, String>> = emptyList(),
            secret: Boolean = false, field: InputField? = null, save: suspend (String) -> Unit) {
            add(Setting(json("key" to key, "label" to label, "group" to group, "type" to type,
                "field" to field?.name, "value" to if (secret) "" else value, "secret" to secret,
                "configured" to (value.toString().isNotEmpty()), "options" to JSONArray(options.map { json("id" to it.first, "name" to it.second) }))) { v ->
                if (type == "choice" && options.none { it.first == v }) reject("无效选项")
                save(v)
            })
        }
        fun toggle(pref: Pref<Boolean>, title: String) =
            row(pref.key, title, pref.value, "switch") { pref.set(it.toBooleanStrict()) }
        fun choice(pref: Pref<String>, title: String, options: List<Pair<String, String>>) =
            row(pref.key, title, pref.value, "choice", options) { pref.set(it) }
        fun <T : Enum<T>> mode(pref: Pref<T>, title: String, label: (T) -> String) {
            val choices = pref.value.declaringJavaClass.enumConstants.orEmpty()
            row(pref.key, title, pref.value.name, "choice", choices.map { it.name to label(it) }) { value ->
                pref.set(choices.first { it.name == value })
            }
        }
        fun number(pref: Pref<Int>, title: String, range: IntRange) =
            row(pref.key, title, pref.value, "number") { v ->
                pref.set(v.toIntOrNull()?.takeIf { it in range } ?: reject("请输入 ${range.first} 到 ${range.last} 的整数"))
            }
        fun field(pref: Pref<String>, target: InputField, secret: Boolean = false) =
            row(pref.key, target.heading, pref.value, "text", secret = secret, field = target) { raw ->
                val value = InputSession.clean(raw, target)
                if (value.isEmpty()) {
                    pref.set("")
                    if (target == InputField.PublicMetaDbKey) app.sources.setProvider(SegmentProvider.PublicMetaDB, false)
                } else {
                    val (check, save) = app.inputTarget(target)
                    check(value)?.let { reject(it) }
                    checkActive()
                    save(value)
                }
            }
        with(settings) {
            val langs = listOf(TrackPreference.SERVER to "跟随服务器", TrackPreference.ORIGINAL to "原始语言") + TrackPreference.LANGUAGES
            choice(audioLanguage, "默认音轨", langs)
            choice(subtitleLanguage, "默认字幕", langs + (TrackPreference.OFF to "关闭"))
            toggle(preferStyledSubtitles, "优先特效字幕")
            toggle(offerNextEpisode, "下一集提示")
            toggle(upNextCountdown, "自动连播倒计时")
            toggle(autoFailover, "播放失败自动换源")
            toggle(playbackOverlay, "播放浮层")
            row("watched", "已看阈值（%）", watchedPercent.value, "number") {
                setWatchedPercent(it.toIntOrNull()?.takeIf { n -> n in 50..100 } ?: reject("请输入 50 到 100 的整数"))
            }
            mode(skipIntro, "跳过片头") { it.label }
            mode(skipRecap, "跳过回顾") { it.label }
            mode(skipCredits, "跳过片尾") { it.label }
            row(skipCreditsMode.key, "片尾方式", skipCreditsMode.value.name, "choice",
                listOf(SkipMode.Auto, SkipMode.Button).map { it.name to it.label }) { skipCreditsMode.set(SkipMode.valueOf(it)) }
            mode(quality, "分辨率") { it.label }
            mode(rankOrder, "排序方式") { it.label }
            mode(imaxMode, "IMAX") { it.label }
            mode(codecAvoid, "视频编码") { it.label }
            mode(bitrateOrder, "同档码率") { it.label }
            number(bitrateCapMbps, "码率上限（Mbps，0 不限）", 0..1000)
            toggle(preferNonDisc, "优先非原盘")
            toggle(preferLossless, "优先无损音轨")
            toggle(acceptLowerResolution, "接受较低分辨率")
            row(hdrOrder.key, "HDR 格式优先级", hdrOrder.value, "order",
                HdrFormat.entries.map { it.name to it.label }) { v ->
                if (HdrFormat.store(HdrFormat.parse(v)) != v) reject("请核对 HDR 格式顺序")
                hdrOrder.set(v)
            }
            field(versionPattern, InputField.VersionPattern)
            group = "影视资料"
            field(tmdbToken, InputField.TmdbToken, true)
            field(tmdbApiBase, InputField.TmdbApiBase)
            field(publicMetaDbKey, InputField.PublicMetaDbKey, true)
            val languages = listOf("zh-CN" to "简体中文", "zh-TW" to "繁體中文（台灣）", "zh-HK" to "繁體中文（香港）",
                "en-US" to "English", "ja-JP" to "日本語", "ko-KR" to "한국어")
            choice(metadataLanguage, "资料语言", languages)
            choice(posterLanguage, "海报语言", languages)
            choice(logoLanguage, "标题语言", languages)
            toggle(animeAliases, "Bangumi 番剧别名")
            toggle(tmdbSearch, "TMDB 搜索")
            toggle(externalRatings, "多方评分")
            group = "弹幕"
            toggle(danmu, "启用弹幕")
            mode(danmuMode, "显示方式") { it.label }
            field(danmuApiBase, InputField.DanmuApiBase)
            field(danmuAppId, InputField.DanmuAppId)
            field(danmuAppSecret, InputField.DanmuAppSecret, true)
            number(danmuRows, "行数", 1..5)
            number(danmuFontSize, "字号", 20..60)
            number(danmuLineGap, "行间距", 0..24)
            number(danmuTopMargin, "上边距", 0..80)
            number(danmuOpacity, "不透明度（%）", 20..100)
            group = "首页"
            choice(homeSource, "首页服务器", listOf("" to "全部") + registry.enabled.filter {
                app.sources.enabled(SourceFeature.Browse, it.id)
            }.map { it.id to it.name })
            choice(heroSource, "主推区来源", listOf("Tmdb" to "TMDB", "Server" to "服务器"))
            choice(tmdbChart, "TMDB 榜单", CatalogChart.entries.map { it.name to it.label })
            toggle(heroRotates, "主推区轮播")
            toggle(trailerAutoplay, "自动播放预告片")
            toggle(trailerSound, "预告片声音")
            toggle(watchingIncludesNextUp, "在看包含下一集")
            toggle(showWatchlistRow, "显示待看")
            toggle(showLatestRow, "显示最新入库")
            group = "网络与缓存"
            mode(proxyKind, "代理类型") { it.label }
            row(proxyAddress.key, "代理地址", proxyAddress.value, "text") {
                if (it.isNotEmpty()) ProxyAddress.check(it)?.let(::reject)
                if (it != proxyAddress.value) proxyPassword.set("")
                proxyAddress.set(it)
            }
            row(proxyUser.key, "代理用户名", proxyUser.value, "text") {
                if (it != proxyUser.value) proxyPassword.set("")
                proxyUser.set(it)
            }
            row(proxyPassword.key, "代理密码", proxyPassword.value, "text", secret = true) { ZLog.secret(it); proxyPassword.set(it) }
            for (api in ProxyApi.entries) {
                val enabled = ProxyApi.parse(proxyApis.value)
                row("proxy-${api.name}", "代理 · ${api.label}", api in enabled, "switch") {
                    proxyApis.set(ProxyApi.store(if (it.toBooleanStrict()) enabled + api else enabled - api))
                }
            }
            field(updateMirror, InputField.UpdateMirror)
            row(metadataCacheMb.key, "资料上限", metadataCacheMb.value, "choice", CacheLimits.metadataMb.map { it.toString() to "$it MB" }) { metadataCacheMb.set(it.toInt()) }
            row(imageCacheMb.key, "图片上限（重启生效）", imageCacheMb.value, "choice", CacheLimits.imagesMb.map { it.toString() to "$it MB" }) { imageCacheMb.set(it.toInt()) }
            row(lanLogPref.key, "局域网日志", lanLog.value, "switch") { setLanLog(it.toBooleanStrict()) }
            toggle(detailPrefetch, "详情页预取")
            toggle(nextPrefetch, "下集预取")
            mode(streamBuffer, "视频预读上限") { "${it.mib} MiB" }
        }
    }

    private fun server(d: JSONObject) = registry.get(d.getString("server")) ?: reject("服务器已移除")
    private fun snapshot() = json(
        "settings" to JSONArray(rows().map { it.view }),
        "servers" to JSONArray(registry.all.map { json("id" to it.id, "name" to it.name,
            "enabled" to it.enabled, "dav" to app.webDav.read(it.id)?.enabled) }),
        "features" to JSONArray(SourceFeature.entries.map { json("name" to it.label, "id" to it.name) }),
    )

    private fun details(s: ServerStatus): JSONObject {
        val c = s.config
        val caps = library.capsOf(s.id)
        val dav = app.webDav.read(s.id)
        return json("server" to s.id, "name" to c.name, "enabled" to c.enabled, "fastest" to c.autoFastest,
            "line" to c.lineId, "lines" to JSONArray(c.lines.map { json("id" to it.id, "name" to it.name,
                "host" to ServerRegistry.hostOf(it.url), "proxy" to it.proxy) }),
            "sync" to c.favoriteSync.ordinal, "syncOptions" to JSONArray(FavoriteSync.entries.map { it.label }),
            "pinyin" to caps.pinyinOverride.ordinal, "ua" to c.ua.mode.ordinal,
            "uaOptions" to JSONArray(UaMode.entries.map { it.label }), "custom" to c.ua.custom.orEmpty(),
            "profile" to caps.streamProfile.ordinal, "profiles" to JSONArray(StreamProfile.entries.map { it.label }),
            "dav" to dav?.let { json("enabled" to it.enabled, "prefix" to it.prefix,
                "directory" to it.directory, "username" to it.username) })
    }

    private suspend fun saveServer(s: ServerStatus, d: JSONObject) {
        val id = s.id
        val value = d.getString("value")
        fun line() = s.config.lines.firstOrNull { it.id == d.getString("line") } ?: reject("线路已变化")
        when (d.getString("key")) {
            "enabled" -> registry.update(id) { it.copy(enabled = value.toBooleanStrict()) }
            "fastest" -> registry.update(id) { it.copy(autoFastest = value.toBooleanStrict()) }
            "sync" -> registry.update(id) { it.copy(favoriteSync = FavoriteSync.entries[value.toInt()], favoriteSyncNote = null) }
            "pinyin" -> library.setPinyinOverride(id, Override.entries[value.toInt()])
            "profile" -> library.setStreamProfile(id, StreamProfile.entries[value.toInt()])
            "ua" -> {
                val mode = UaMode.entries[value.toInt()]
                if (mode == UaMode.Custom && s.config.ua.custom.isNullOrBlank()) reject("请先填写自定义 User-Agent")
                library.setUa(id, mode)
            }
            "custom" -> {
                if (value.isBlank()) reject("请填写 User-Agent")
                InputSession.checkUserAgent(value)?.let(::reject)
                library.setUa(id, UaMode.Custom, value)
            }
            "line" -> registry.selectLine(id, line().id)
            "proxy" -> registry.setLineProxy(id, line().id, value.toBooleanStrict())
            "addLine" -> registry.addLine(id, d.optString("name").trim(), value.trim())?.let(::reject)
            "move" -> registry.move(id, value.toInt().coerceIn(-1, 1))
            "home", "search" -> {
                val lib = library.libraries(id).firstOrNull { it.id == d.getString("library") } ?: reject("媒体库已变化")
                checkActive()
                if (d.getString("key") == "home") library.setOnHome(id, lib.id, value.toBooleanStrict())
                else library.setInSearch(id, lib.id, value.toBooleanStrict())
            }
            else -> reject("无效设置")
        }
    }

    private suspend fun sources(d: JSONObject): JSONObject {
        val feature = SourceFeature.valueOf(d.getString("feature"))
        val sources = app.sources
        fun items() = when (feature) {
            SourceFeature.Segments -> sources.providers().map { Triple(it.provider.name, it.provider.label, it.enabled) }
            SourceFeature.Metadata -> sources.metadata().map { Triple(it.key, it.label, it.enabled) }
            else -> sources.inOrder(feature, registry.all).map { Triple(it.id, it.name, sources.enabled(feature, it.id)) }
        }
        val id = d.optString("id")
        if (d.optBoolean("reset") && feature != SourceFeature.Segments) {
            sources.followServerOrder(feature)
        } else if (id.isNotEmpty()) {
            if (items().none { it.first == id }) reject("来源已变化")
            val delta = d.optInt("move").coerceIn(-1, 1)
            if (feature == SourceFeature.Segments) {
                val p = SegmentProvider.valueOf(id)
                if (delta != 0) sources.moveProvider(p, delta)
                else {
                    if (p.needsKey && settings.publicMetaDbKey.value.isBlank() && d.getBoolean("enabled")) reject("请先设置 PublicMetaDB 密钥")
                    sources.setProvider(p, d.getBoolean("enabled"))
                }
            } else if (delta == 0) sources.set(feature, id, d.getBoolean("enabled"))
            else if (feature == SourceFeature.Metadata) sources.moveMetadata(id, delta)
            else sources.moveServer(feature, id, delta)
        }
        return json("feature" to feature.name, "label" to feature.label, "items" to JSONArray(items().map {
            json("id" to it.first, "name" to it.second, "enabled" to it.third)
        }))
    }

    suspend fun handle(op: String, d: JSONObject): JSONObject {
        checkActive()
        return when (op) {
            "settings" -> snapshot()
            "saveSetting" -> {
                val key = d.getString("key")
                val value = d.getString("value")
                if (value.toByteArray().size > InputSession.MAX_BYTES) reject("内容过长")
                val row = rows().singleOrNull { it.view.getString("key") == key } ?: reject("无效设置")
                row.save(value)
                snapshot()
            }
            "sources" -> sources(d)
            "libraries" -> json("items" to JSONArray(library.libraries(server(d).id).map {
                json("id" to it.id, "name" to it.name, "home" to it.onHome, "search" to it.inSearch)
            }))
            else -> {
                val s = server(d)
                when (op) {
                    "serverSettings" -> Unit
                    "saveServer" -> saveServer(s, d)
                    "saveWebDav" -> {
                        val store = app.webDav
                        val next = if (d.optBoolean("remove")) null else try {
                            WebDavMapping.create(d.getString("prefix"), d.getString("directory"), d.getString("username"),
                                d.getString("password"), d.getBoolean("enabled"), store.read(s.id))
                        } catch (e: IllegalArgumentException) { reject(e.message ?: "请核对映射") }
                        store.save(s.id, next)
                    }
                    else -> reject("无效操作")
                }
                details(server(d))
            }
        }
    }
}
