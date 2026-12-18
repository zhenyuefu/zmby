package app.zmby.data

import androidx.core.content.edit
import android.content.Context
import app.zmby.emby.EmbyClient
import app.zmby.emby.ServerSession
import app.zmby.emby.SystemInfoPublic
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/** User override for a detected capability. */
enum class Override { Auto, On, Off }

/** Playback policy only. The actual transport is selected per playback attempt. */
enum class StreamProfile(val label: String, val hint: String) {
    Auto("自动", "根据视频响应、吞吐、缓冲消耗和限频情况调整取流"),
    Standard("兼容", "自动取流先直连，播放失败后尝试一次本地转发"),
    Strm("STRM 快启", "跳过路径和隐藏原盘探测，适合普通视频。原盘识别异常时选兼容"),
    Cloud("302 网盘稳控", "自动取流走本地转发，视频单连接，连续拖动时减少请求，取流遇限频时冷却"),
    Overseas("海外 Emby", "自动取流走本地转发，按需并发预读。严格限频的服请选网盘稳控"),
    HighBitrate("高码率分片", "自动取流走本地转发，按码率增大预读。仅用于允许多连接的线路");

    val parallel get() = this == Overseas || this == HighBitrate
    val preferRelay get() = this == Auto || this == Cloud || parallel
}

/** Last observed delivery capability. No host, URL, signature or media identifier is persisted. */
enum class StreamDelivery(val hint: String) {
    Adaptive("上次视频支持分片，按吞吐和缓冲消耗调整并发"),
    External("上次视频跳转至外部站点，使用单连接稳控"),
    Single("上次视频缺少可靠的分段校验信息，使用单连接缓冲"),
    Limited("上次视频遇到限频，冷却后先用单连接"),
}

enum class StreamBuffer(val mib: Int) { Small(4), Normal(8), Large(16) }

/**
 * What the app has learned about one server, plus the user's overrides. Each fact is probed once
 * and re-checked after [RECHECK_MS]; a server's facts never stand in for another server's.
 */
@Serializable
data class ServerCaps(
    /** "" or "/emby": the path prefix under which stream Range requests work; null = not probed. */
    val rangePrefix: String? = null,
    /** True for a video redirect, false for a direct 206 response, null when unconfirmed. */
    val redirects: Boolean? = null,
    val streamCheckedAt: Long = 0,
    /** SearchTerm matches pinyin initials (a server-side plugin); null = unknown. */
    val pinyin: Boolean? = null,
    val pinyinCheckedAt: Long = 0,
    val pinyinOverride: Override = Override.Auto,
    /** Server version at the last pinyin probe; a new version is probed again. */
    val version: String? = null,
    /** Verified line URLs and their advertised instance IDs, scoped by the registry key. */
    val morePlayLines: Map<String, String> = emptyMap(),
    val streamProfile: StreamProfile = StreamProfile.Auto,
    /** Only apply stream observations to the line on which they were made. */
    val streamLine: String? = null,
    /** Time to the first video Range response, for starts without a line measurement. */
    val streamLatencyMs: Long? = null,
    val streamDelivery: StreamDelivery? = null,
) {
    fun streamStale(now: Long) = rangePrefix == null || now - streamCheckedAt > RECHECK_MS

    val supportsPinyin: Boolean
        get() = when (pinyinOverride) {
            Override.On -> true
            Override.Off -> false
            Override.Auto -> pinyin == true
        }

    companion object {
        const val RECHECK_MS = 7L * 24 * 3600 * 1000
    }
}

internal fun ServerCapsStore.recordProduct(key: String, base: String, info: SystemInfoPublic) {
    val line = EmbyClient.normalizeBaseUrl(base)
    val instance = info.id.orEmpty().takeIf { info.productName?.trim().equals("MorePlay Emby Compatible", true) }
    if (get(key).morePlayLines[line] == instance) return
    update(key) { caps ->
        caps.copy(morePlayLines = if (instance == null) caps.morePlayLines - line else caps.morePlayLines + (line to instance))
    }
}

internal fun ServerCapsStore.isMorePlay(session: ServerSession): Boolean {
    val lines = get(session.capsKey).morePlayLines
    if (lines.isEmpty()) return false
    val instance = lines[EmbyClient.normalizeBaseUrl(session.baseUrl)] ?: return false
    return session.serverId.isNullOrBlank() || instance == session.serverId
}

interface ServerCapsStore {
    fun get(server: String): ServerCaps
    fun update(server: String, change: (ServerCaps) -> ServerCaps): ServerCaps
}

class MemoryCapsStore : ServerCapsStore {
    private val map = ConcurrentHashMap<String, ServerCaps>()
    override fun get(server: String) = map[server] ?: ServerCaps()
    @Synchronized
    override fun update(server: String, change: (ServerCaps) -> ServerCaps) = change(get(server)).also { map[server] = it }
}

/** Kept in app-private preferences as one JSON object per server. */
class PrefsCapsStore(context: Context) : ServerCapsStore {
    private val prefs = context.getSharedPreferences("server_caps", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val cache = ConcurrentHashMap<String, ServerCaps>()

    override fun get(server: String): ServerCaps = cache.getOrPut(server) {
        prefs.getString(server, null)?.let { runCatching { json.decodeFromString(ServerCaps.serializer(), it) }.getOrNull() } ?: ServerCaps()
    }

    @Synchronized
    override fun update(server: String, change: (ServerCaps) -> ServerCaps): ServerCaps {
        val next = change(get(server))
        cache[server] = next
        Disk.write { prefs.edit { putString(server, json.encodeToString(ServerCaps.serializer(), next)) } }
        return next
    }
}
