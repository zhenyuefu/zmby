package app.zmby.playback

import android.content.SharedPreferences
import androidx.core.content.edit
import app.zmby.data.Disk
import app.zmby.emby.BaseItemDto
import app.zmby.emby.UserItemData
import app.zmby.emby.msToTicks
import app.zmby.media.discEpisodes
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The physical range stays intact on every request. This coordinate exists only on this device. */
@Serializable
data class DiscEpisode(val server: String, val itemId: String, val season: Int, val first: Int, val last: Int, val number: Int) {
    companion object {
        fun of(server: String, item: BaseItemDto, number: Int?): DiscEpisode? {
            val span = item.discEpisodes ?: return null
            if (number == null || number !in span) return null
            return DiscEpisode(server, item.id, requireNotNull(item.parentIndexNumber), span.first, span.last, number)
        }
    }
}

@Serializable
data class DiscProgress(
    val key: DiscEpisode, val sourceId: String, val seriesId: String?, val seriesName: String?,
    val durationMs: Long?, val positionMs: Long, val played: Boolean, val updatedAt: Long,
) {
    fun data() = UserItemData(playbackPositionTicks = msToTicks(positionMs), played = played,
        lastPlayedDate = Instant.ofEpochMilli(updatedAt).toString())

    fun resume(source: String, duration: Long, percent: Int): Long =
        if (sourceId == source && durationMs == duration && !played)
            WatchThreshold.startPosition(positionMs, duration, percent) else 0L

    /** Carry only display metadata into 在看. Re-fetch the physical item before playing it. */
    fun display() = BaseItemDto(id = key.itemId, type = "Episode", seriesId = seriesId, seriesName = seriesName,
        parentIndexNumber = key.season, indexNumber = key.number, runTimeTicks = durationMs?.let(::msToTicks), userData = data())
}

/** Own preference namespace, no file paths, playback URLs or credentials. Construct on IO. */
class DiscProgressStore(private val prefs: SharedPreferences, private val persist: (() -> Unit) -> Unit = Disk::write) {
    private val json = Json { ignoreUnknownKeys = true }
    private val entries = MutableStateFlow(prefs.all.values.mapNotNull { raw ->
        runCatching { json.decodeFromString(DiscProgress.serializer(), raw as String) }.getOrNull()
    }.associateBy { it.key })
    val records = entries.asStateFlow()

    @Synchronized
    internal fun save(record: DiscProgress) {
        entries.value = entries.value + (record.key to record)
        persist { prefs.edit { putString(json.encodeToString(DiscEpisode.serializer(), record.key),
            json.encodeToString(DiscProgress.serializer(), record)) } }
    }

    @Synchronized
    fun removeServer(server: String) {
        val keys = entries.value.keys.filter { it.server == server }
        entries.value = entries.value - keys.toSet()
        persist { prefs.edit { for (key in keys) remove(json.encodeToString(DiscEpisode.serializer(), key)) } }
    }

    suspend fun mark(key: DiscEpisode, item: BaseItemDto, source: String, played: Boolean) = withContext(Dispatchers.Default) {
        save(DiscProgress(key, source, item.seriesId, item.seriesName, null, 0, played, System.currentTimeMillis()))
    }
}

/** Only a successfully served playlist clip may get this reporter. Never send its clock to Emby. */
internal class DiscReporter(
    private val store: DiscProgressStore?, private val key: DiscEpisode, private val item: BaseItemDto,
    private val source: String, private val duration: Long, private val percent: Int,
) : PlaybackReporter {
    override suspend fun start(positionMs: Long) = Unit
    override suspend fun progress(positionMs: Long, paused: Boolean) = record(positionMs, false)
    override suspend fun stopped(positionMs: Long) = record(positionMs, WatchThreshold.isWatched(positionMs, duration, percent))
    override suspend fun markPlayed() = record(0, true)
    override suspend fun finish(positionMs: Long?, watched: Boolean) = record(positionMs ?: 0, watched)

    private suspend fun record(position: Long, played: Boolean) {
        if (!played && position !in 1..duration) return
        withContext(Dispatchers.Default) {
            store?.save(DiscProgress(key, source, item.seriesId, item.seriesName, duration,
                if (played) 0 else position, played, System.currentTimeMillis()))
        }
    }
}
