package app.zmby.ui.screens

import app.zmby.aggregate.WatchingMerge.latestPlayback
import app.zmby.data.withSharedPlayback
import app.zmby.data.newestProgress
import app.zmby.data.withPlaybackProgress
import app.zmby.emby.UserItemData
import app.zmby.media.discEpisodes
import app.zmby.playback.DiscEpisode
import app.zmby.playback.DiscProgress
import app.zmby.playback.SavedPlayback
import app.zmby.playback.WatchThreshold

/**
 * The versions on screen with each copy's merged progress (ui-spec §2.18 在看合并): per copy, the
 * newest of the server's own answer, what the 在看 lists and stop reports last stored and this
 * run's reports. [default] is what the play button starts until a version is picked on this visit.
 */
internal class VersionProgress(val ordered: List<Version>, val default: Version?) {
    /** [v] with its merged progress. */
    fun of(v: Version): Version = ordered.firstOrNull { it.key == v.key } ?: v
}

internal fun sharedVersionProgress(
    versions: VersionsState, stored: List<app.zmby.data.ServerItem>, local: Map<String, UserItemData>,
    order: Map<String, Int>, memory: SavedPlayback?, percent: Int, seriesMemory: SavedPlayback? = null,
    episode: Int? = null, discRecords: Map<DiscEpisode, DiscProgress> = emptyMap(),
): VersionProgress {
    val cached = stored.groupBy { it.key }.mapNotNull { (key, refs) ->
        refs.mapNotNull { it.item.userData }.maxWithOrNull(compareBy<UserItemData, Long?>(nullsFirst()) {
            app.zmby.emby.embyTime(it.lastPlayedDate)
        }.thenBy { it.played }.thenBy { it.playbackPositionTicks })?.let { key to it }
    }.toMap()
    val records = newestProgress(cached, local)
    val own = versions.ordered.map { v ->
        val item = if (v.item.rangeEnd != null && v.item.discEpisodes == null && app.zmby.media.isDiscImage(v.source))
            v.item.copy(mediaSources = listOf(v.source)) else v.item
        val key = DiscEpisode.of(v.server.id, item, episode)
        if (key == null) v.copy(item = v.ref.withPlaybackProgress(records).item)
        else {
            val clip = discRecords[key]?.takeIf { it.played || it.sourceId == v.source.id }
            v.copy(item = item.copy(userData = clip?.data(), runTimeTicks = clip?.durationMs?.let { app.zmby.emby.msToTicks(it) }))
        }
    }
    val confirmed = versions.copies.mapTo(hashSetOf()) { it.key }
    val possible = own.filterNot { it.ref.key in confirmed }.mapTo(hashSetOf()) { it.ref.key }
    val candidates = own.filter { it.ref.key in confirmed }.map { it.ref } +
        stored.filterNot { it.key in possible }.map { it.withPlaybackProgress(records) }
    // One disc can appear on several episodes. Never project a single episode's
    // position onto it, or the disc's watched state onto the single files.
    val mixed = own.any { DiscEpisode.of(it.server.id, it.item, episode) != null } ||
        own.any { it.item.rangeEnd != null } && own.any { it.item.rangeEnd == null }
    val progress = latestPlayback(if (mixed) candidates.filterNot { it.item.groupedResource } else candidates, order)
    // Choose the preferred physical edition before projecting the work's position onto its copies.
    val preferred = playbackDefault(own, memory, percent, seriesMemory)
    val shared = own.map { v -> if ((!mixed || !v.item.groupedResource) && v.ref.key in confirmed) v.copy(item = v.item.withSharedPlayback(progress)) else v }
    return VersionProgress(shared, shared.firstOrNull { it.key == preferred?.key })
}

/**
 * The version that plays until one is picked (ui-spec §2.18): the newest activity on any copy of
 * [ordered] (merged progress, ranked order) decides, as in 在看. A resume point (before the watch
 * threshold) plays its own copy from there unless the last successful start here ([memory]) is that
 * copy or came later; otherwise the remembered version while still valid, then the ranked first.
 */
internal fun playbackDefault(ordered: List<Version>, memory: SavedPlayback?, percent: Int, seriesMemory: SavedPlayback? = null): Version? {
    val remembered = memory?.let { m -> ordered.firstOrNull { it.ref.server == m.server && it.item.id == m.itemId && it.source.id == m.selection.sourceId } }
    fun time(v: Version) = app.zmby.emby.embyTime(v.item.userData?.lastPlayedDate)
    fun previousEdition(candidates: List<Version>): Version? {
        val edition = seriesMemory?.edition ?: return null
        val sameSeries = candidates.filter { it.server.id == seriesMemory.server && it.item.seriesId != null && it.item.seriesId == seriesMemory.seriesId }
        return sameSeries.map { it to app.zmby.playback.EpisodeEdition.of(it.source) }
            .filter { (_, e) -> (edition.resolution != null && e.resolution == edition.resolution) ||
                (edition.resolution == null && edition.releaseHash != null && e.releaseHash == edition.releaseHash) }
            .minWithOrNull(compareBy<Pair<Version, app.zmby.playback.EpisodeEdition>> { edition.releaseHash == null || it.second.releaseHash != edition.releaseHash }
                .thenBy { edition.codec != null && it.second.codec != edition.codec }
                .thenBy { val rate = it.second.bitrate
                    if (rate == null || edition.bitrate == null) Long.MAX_VALUE else kotlin.math.abs(rate - edition.bitrate) })?.first
    }
    // Equal or missing times keep the ranked order.
    val latest = ordered
        .filter { it.item.userData?.played == true || it.item.resumeMs > 0 }
        .maxWithOrNull(compareBy(nullsFirst()) { time(it) })
    val resumes = latest != null && latest.item.userData?.played != true &&
        WatchThreshold.startPosition(latest.item.resumeMs, latest.item.runtimeMs, percent) > 0
    if (latest == null || !resumes) return remembered ?: previousEdition(ordered) ?: ordered.firstOrNull()
    if (latest.item.discEpisodes != null) return latest
    if (memory != null && remembered != null) {
        if (remembered.ref.key == latest.ref.key) return remembered
        val at = time(latest)
        if (at == null || at < memory.playedAt) return remembered
    }
    val sameCopy = ordered.filter { it.ref.key == latest.ref.key }
    return previousEdition(sameCopy) ?: sameCopy.first()
}
