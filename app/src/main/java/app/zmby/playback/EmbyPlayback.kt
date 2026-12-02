package app.zmby.playback

import app.zmby.media.DiscFormat
import app.zmby.media.forDisplayCache
import app.zmby.media.discFormat
import app.zmby.media.needsDiscProbe
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import app.zmby.emby.BaseItemDto
import app.zmby.emby.EmbyClient
import app.zmby.emby.EmbyException
import app.zmby.emby.MediaSourceInfo
import app.zmby.emby.PlaybackReport
import app.zmby.emby.ServerSession
import app.zmby.emby.msToTicks
import app.zmby.emby.ticksToMs
import app.zmby.log.ZLog
import app.zmby.data.isMorePlay
import app.zmby.data.Override
import app.zmby.data.ServerCapsStore
import app.zmby.data.ServerCaps
import app.zmby.zidoo.ExternalSubtitle
import app.zmby.zidoo.ZidooLaunchRequest
import app.zmby.zidoo.ZidooTracks
import app.zmby.zidoo.ZidooPlayer.SubtitleDelivery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import app.zmby.zidoo.ZidooLaunchSpec
import app.zmby.zidoo.buildZidooLaunch

/** Sends one playback's start/progress/stop to the server that owns the media source. */
class EmbyPlaybackReporter(
    private val client: EmbyClient,
    private val session: ServerSession,
    private val itemId: String,
    private val mediaSourceId: String,
    private val playSessionId: String?,
    private val runTimeTicks: Long?,
) : PlaybackReporter {

    override suspend fun start(positionMs: Long) = send("start", positionMs) {
        client.reportStart(session, report(positionMs, paused = false, event = null))
    }

    override suspend fun progress(positionMs: Long, paused: Boolean) = send(if (paused) "progress(paused)" else "progress", positionMs) {
        client.reportProgress(session, report(positionMs, paused, event = if (paused) "Pause" else "TimeUpdate"))
    }

    override suspend fun stopped(positionMs: Long) = send("stopped", positionMs) {
        client.reportStopped(session, report(positionMs, paused = false, event = null))
    }

    override suspend fun markPlayed() = send("played", 0) {
        client.setPlayed(session, itemId, true)
    }

    private fun report(positionMs: Long, paused: Boolean, event: String?) = PlaybackReport(
        itemId = itemId,
        mediaSourceId = mediaSourceId,
        playSessionId = playSessionId,
        positionTicks = msToTicks(positionMs),
        isPaused = paused,
        eventName = event,
        runTimeTicks = runTimeTicks,
    )

    // A missed report must never break playback; the next one carries the position again.
    private suspend fun send(what: String, positionMs: Long, block: suspend () -> Unit) {
        try {
            block()
            ZLog.i(TAG, "report $what ok item=$itemId pos=${positionMs}ms")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ZLog.w(TAG, "report $what failed item=$itemId pos=${positionMs}ms: $e")
        }
    }

    private companion object {
        const val TAG = "Report"
    }
}

/** Everything needed to launch the player and report the playback afterwards. */
data class PreparedPlayback(
    val launch: ZidooLaunchSpec,
    val reporter: EmbyPlaybackReporter,
    val startPositionMs: Long,
    val runtimeMs: Long?,
    /** Set when the video goes out as a local .strm with the chosen subtitle beside it; release it after playback. */
    val local: LocalStrmSession? = null,
    /** The languages played, carried over to the next episode or another version. */
    val languages: TrackLanguages? = null,
    /** Available only on the first automatic direct attempt. Captures this exact source and tracks. */
    val retryWithRelay: (suspend (Long) -> PreparedPlayback)? = null,
    val statusPaths: Set<String> = setOf(launch.uri),
    /** Revokes this attempt's relay URL when the player has returned or launch failed. */
    val releaseRelay: () -> Unit = {},
    val selection: PlaybackSelection? = null,
    /** Actual release selected by PlaybackInfo, carried to the next episode only. */
    val version: MediaSourceInfo? = null,
    val disc: DiscFormat? = null,
    val relaysRequiredHeaders: Boolean = false,
    val relayFailure: () -> String? = { null },
)

/** The user's track picks in Emby stream indexes; null = the server's default for this user. */
data class TrackChoice(val audio: Int? = null, val subtitle: Int? = null)

/**
 * 弹幕 as the player's second subtitle for one playback (danmu design: 播放器字幕): the comments,
 * and the layout used to generate the file before launch. [waitMs] optionally bounds the wait.
 */
class DanmuSubtitle(
    val comments: suspend () -> List<app.zmby.danmu.Danmaku>?,
    val config: app.zmby.danmu.DanmuAss.Config,
    val waitMs: Long? = null,
)

class PlaybackPreparer(
    private val client: EmbyClient,
    private val probe: StreamProbe,
    private val caps: ServerCapsStore,
    private val relay: StreamRelay? = null,
    private val localStrm: LocalStrmPreparer? = null,
    private val now: () -> Long = System::currentTimeMillis,
    private val artwork: suspend (ServerSession, BaseItemDto) -> PlaybackImages = { _, _ -> PlaybackImages() },
    /** Whether a URL goes through the proxy (设置 › 网络); such a stream plays through [relay]. */
    private val proxied: (String) -> Boolean = { false },
) {

    private val knownDiscs = MutableStateFlow<Map<String, DiscFormat>>(emptyMap())
    val discFormats = knownDiscs.asStateFlow()

    private data class DiscKey(val session: ServerSession, val item: String, val source: String, val morePlay: Boolean)
    private val inspections = app.zmby.net.RequestCache<DiscKey, DiscInspection?>(256, { answer ->
        when {
            answer == null -> 0L
            answer.recognized -> 10 * 60_000L
            else -> 15_000L
        }
    })

    private suspend fun inspect(session: ServerSession, item: String, source: String, load: suspend () -> DiscInspection?): DiscInspection? {
        val morePlay = caps.isMorePlay(session)
        val answer = inspections.get(DiscKey(session, item, source, morePlay), load)
        if ((morePlay || answer?.recognized == true) && session.id.isNotBlank()) rememberDisc("${session.id}:$item:$source", answer?.format)
        return answer
    }

    private fun rememberDisc(key: String, format: DiscFormat?) {
        knownDiscs.update { old ->
            if (old[key] == format) old else if (format == null) old - key else old.toMutableMap().apply {
                if (size >= 256 && key !in this) remove(keys.first())
                put(key, format)
            }
        }
    }

    suspend fun inspectSelectedDisc(session: ServerSession, itemId: String, shown: MediaSourceInfo) {
        discFormat(shown)?.let { format ->
            inspections.invalidate(DiscKey(session, itemId, shown.id, caps.isMorePlay(session)))
            inspect(session, itemId, shown.id) { DiscInspection(format) }
            return
        }
        if (!shouldInspect(shown, null, caps.isMorePlay(session))) {
            if (caps.isMorePlay(session)) rememberDisc("${session.id}:$itemId:${shown.id}", null)
            return
        }
        inspect(session, itemId, shown.id) {
            val info = client.playbackInfo(session, itemId, 0, shown.id, isPlayback = false)
            val source = info.mediaSources.firstOrNull { it.id == shown.id && !it.loadingResource } ?: return@inspect null
            discFormat(source)?.let { return@inspect DiscInspection(it) }
            if (!shouldInspect(source, shown, caps.isMorePlay(session))) return@inspect DiscInspection(null)
            val endpoint = endpoint(session, itemId, source, info.playSessionId)
            inspectEndpoint(session, endpoint)
        }
    }

    private fun shouldInspect(source: MediaSourceInfo, shown: MediaSourceInfo?, morePlay: Boolean): Boolean {
        val candidate = source.needsDiscProbe() || shown?.needsDiscProbe() == true
        if (!morePlay) return candidate
        val hints = listOfNotNull(source, shown)
        if (hints.any { it.container.equals("strm", true) || it.path?.substringBefore('?')?.endsWith(".strm", true) == true }) return true
        val gateway = hints.any { hint -> listOfNotNull(hint.path, hint.directStreamUrl).any(StreamProbe::isGateway) }
        if (!candidate && !gateway) return false
        return hints.none { hint ->
            val container = hint.container?.lowercase()
            (container in StreamProbe.VIDEO_EXTENSIONS && !(gateway && container == "mp4")) ||
                listOfNotNull(hint.path, hint.name).any { value ->
                    val name = value.substringBefore('?').substringAfterLast('/').substringAfterLast('\\').lowercase()
                    name != "stream.mp4" && name.substringAfterLast('.', "") in StreamProbe.VIDEO_EXTENSIONS
                }
        }
    }

    private class Endpoint(val url: String, val media: MorePlayStream?, val direct: Boolean)

    private suspend fun endpoint(session: ServerSession, item: String, source: MediaSourceInfo, playSession: String?): Endpoint {
        val morePlay = caps.isMorePlay(session)
        val direct = StreamUrls.direct(session.baseUrl, source, session.accessToken, morePlay)
        val raw = direct ?: client.streamUrl(session, item, source, playSession)
        val agent = client.identity(session).userAgent
        val media = if (morePlay) MorePlayStream.create(raw, session.baseUrl, source.requiredHttpHeaders, agent) else null
        if (media != null && (media.requiresHeaders || (direct != null && source.addApiKey == false))) return Endpoint(raw, media, direct != null)
        val url = checkedUrl(session, raw)
        return Endpoint(url, if (url != raw && morePlay) MorePlayStream.create(url, session.baseUrl, source.requiredHttpHeaders, agent) else media, direct != null)
    }

    private suspend fun inspectEndpoint(session: ServerSession, endpoint: Endpoint, onPointer: (MorePlayStream) -> Unit = {}): DiscInspection? =
        if (endpoint.media != null) probe.inspectMorePlay(endpoint.media, onPointer = onPointer) else probe.inspectDisc(endpoint.url, client.identity(session).userAgent)

    suspend fun prepare(
        session: ServerSession,
        item: BaseItemDto,
        requestedStartMs: Long,
        mediaSourceId: String? = null,
        watchedPercent: Int = WatchThreshold.DEFAULT_PERCENT,
        picked: TrackChoice = TrackChoice(),
        /** How the target player takes an external subtitle. */
        subtitles: SubtitleDelivery = SubtitleDelivery.IntentExtras,
        /** Language preference for tracks the user did not pick ([TrackPreference]). */
        audioLanguage: String = TrackPreference.SERVER,
        subtitleLanguage: String = TrackPreference.SERVER,
        /** 特效字幕优先 ([TrackPreference.choose]). */
        preferStyledSubtitles: Boolean = false,
        /** 弹幕 baked into the subtitle the player shows; only with [SubtitleDelivery.LocalStrm]. */
        danmu: DanmuSubtitle? = null,
        preferredVersion: MediaSourceInfo? = null,
        bluRayMenu: Boolean = false,
    ): PreparedPlayback {
        val startPositionMs = WatchThreshold.startPosition(requestedStartMs, item.runtimeMs, watchedPercent)
        if (startPositionMs != requestedStartMs) {
            ZLog.i(TAG, "resume ${requestedStartMs}ms is past $watchedPercent% of ${item.runtimeMs}ms; starting over")
        }
        val info = client.playbackInfo(session, item.id, startPositionMs, mediaSourceId)
        info.errorCode?.let { throw EmbyException("服务器拒绝播放（$it）") }
        val playable = info.mediaSources.filterNot { it.loadingResource }
        if (playable.isEmpty() && info.mediaSources.isNotEmpty()) throw EmbyException("服务器仍在查找资源，请稍后重试")
        val source = chooseSource(playable, mediaSourceId ?: EpisodeContinuation.source(playable, preferredVersion)?.id)
        val runTimeTicks = source.runTimeTicks ?: item.runTimeTicks
        val images = try { artwork(session, item) }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { ZLog.w(TAG, "cached playback artwork unavailable", e); PlaybackImages() }
        val tracks = TrackPreference.choose(source, picked, audioLanguage, subtitleLanguage, item.originalLanguage ?: images.originalLanguage, preferStyledSubtitles)
        val endpoint = endpoint(session, item.id, source, info.playSessionId)
        val shown = item.mediaSources.firstOrNull { it.id == source.id }
        val declared = discFormat(source) ?: shown?.let(::discFormat)
        var pointer: MorePlayStream? = null
        var inspected = if (declared == null && shouldInspect(source, shown, endpoint.media != null)) {
            inspect(session, item.id, source.id) {
                inspectEndpoint(session, endpoint) { pointer = it }
            }
        } else null
        val wrapper = endpoint.media
        // Even an explicitly named film.iso.strm can deliver text at its playback endpoint.
        // A preview can cache the format, but only this playback may supply its signed URL.
        val declaredWrapper = declared != null && wrapper != null && (
            StreamProbe.isGateway(wrapper.url.encodedPath) ||
                listOfNotNull(wrapper.url.encodedPath, source.path, source.name, shown?.path, shown?.name).any {
                    it.substringBefore('?').substringBefore('#').endsWith(".strm", true)
                } || source.container.equals("strm", true) || shown?.container.equals("strm", true))
        if (wrapper != null && pointer == null) {
            if (declaredWrapper) pointer = probe.resolvePointer(wrapper)
            else if (inspected?.pointerKey != null) {
                inspected = probe.inspectMorePlay(wrapper, previous = inspected) { pointer = it }
            }
        }
        val media = pointer ?: wrapper
        val directUrl = pointer?.url?.toString() ?: endpoint.url
        val disc = declared ?: pointer?.let { app.zmby.media.discPathFormat(it.url.encodedPath) } ?: inspected?.format
        val iso = disc == DiscFormat.Iso
        // Preserve the signed upstream URL. The Zidoo identifies HTTP images by the player-facing path.
        val needsIsoAlias = iso && directUrl.toHttpUrlOrNull()?.encodedPath?.endsWith(".iso", ignoreCase = true) != true
        val fileName = if (media != null) source.fileName?.substringBefore('?')?.substringBefore('#') else source.fileName
        val relayName = if (iso) "disc.iso" else fileName
        val transport = caps.get(session.capsKey).relay
        val path = media?.url?.encodedPath.orEmpty()
        val quarkProxy = path.contains("/spider/") && path.substringAfter("/spider/").contains("/proxy/quark/")
        val retryUsed = java.util.concurrent.atomic.AtomicBoolean(false)
        suspend fun build(relayed: Boolean, attemptStartMs: Long = startPositionMs): PreparedPlayback {
            var relayUrl: String? = null
            val relayFailure = java.util.concurrent.atomic.AtomicReference<String?>()
            try {
                if (relayed) withContext(Dispatchers.IO) {
                    // Capture before returning to the caller so cancellation can still revoke it.
                    val localRelay = requireNotNull(relay)
                    val external = media != null && !MorePlayStream.sameOrigin(media.url, requireNotNull(session.baseUrl.toHttpUrlOrNull()))
                    relayUrl = if (media != null && (external || pointer != null)) {
                        localRelay.register(media, relayName, relayFailure::set, cacheDisc = iso) {
                            if (!caps.isMorePlay(session)) return@register null
                            val fresh = client.playbackInfo(session, item.id, attemptStartMs, source.id, isPlayback = false)
                            val same = fresh.mediaSources.firstOrNull { it.id == source.id && !it.loadingResource } ?: return@register null
                            val freshMedia = endpoint(session, item.id, same, fresh.playSessionId).media ?: return@register null
                            if (pointer != null) probe.resolvePointer(freshMedia) else freshMedia
                        }
                    } else if (media != null && (media.requiresHeaders || (iso && quarkProxy))) {
                        localRelay.register(media, relayName, relayFailure::set, cacheDisc = iso, refresh = null)
                    } else localRelay.register(directUrl, relayName, client.identity(session).userAgent,
                        cacheDisc = iso && media != null, onMorePlayFailure = if (media != null) relayFailure::set else null)
                }
                val url = relayUrl ?: directUrl
                val viaIntent = subtitles == SubtitleDelivery.IntentExtras
                val danmuLocal = if (!iso && danmu != null && subtitles == SubtitleDelivery.LocalStrm && localStrm != null) {
                    danmuSession(session, item, source, tracks, url, danmu, localStrm)
                } else null
                val (audioIdx, subtitleIdx) = ZidooTracks.choose(source, tracks.audio, tracks.subtitle, externalAllowed = viaIntent)
                val externals = if (viaIntent) externalSubtitles(session, item, source) else emptyList()
                ZLog.i(
                    TAG,
                    "source ${source.id} via ${if (endpoint.direct) "DirectStreamUrl" else "/Videos/stream"}; " +
                        "tracks emby=$tracks default=(${source.defaultAudioStreamIndex},${source.defaultSubtitleStreamIndex}) -> zidoo audio=$audioIdx sub=$subtitleIdx; external subs=${externals.size}",
                )
                // An external subtitle for com.zidoo.player: the video URL (direct or relay, unchanged) goes
                // into a local .strm next to the downloaded subtitle; subtitlePid replaces subtitle_idx.
                val localSub = if (!iso && danmuLocal == null && subtitles == SubtitleDelivery.LocalStrm && localStrm != null) {
                    ZidooTracks.wantedSubtitle(source, tracks.subtitle)?.let { idx -> source.mediaStreams.firstOrNull { it.index == idx && LocalStrm.supports(it) } }
                } else null
                val local = danmuLocal ?: localSub?.let { stream ->
                    val subtitleUrl = StreamUrls.subtitle(session.baseUrl, item.id, source, stream, session.accessToken)
                        ?: throw SubtitlePrepareException("字幕没有下载地址")
                    val key = LocalStrm.sourceKey(session.serverId ?: session.capsKey, item.id, source.id)
                    localStrm!!.prepare(url, key, stream, subtitleUrl).also {
                        ZLog.i(TAG, "external subtitle ${stream.index} (${stream.codec}) -> ${it.subtitle?.path}, pid ${it.subtitlePid}")
                    }
                }
                val launch = buildZidooLaunch(
                    ZidooLaunchRequest(
                        url = local?.uri ?: url,
                        container = if (iso) "iso" else source.container,
                        title = item.displayTitle,
                        startPositionMs = attemptStartMs,
                        loadingImageUrl = images.backdrop,
                        clearLogoUrl = images.logo,
                        subtitleSearchTitle = subtitleSearchTitle(item),
                        fileName = fileName,
                        userAgent = client.identity(session).userAgent,
                        audioIdx = audioIdx,
                        subtitleIdx = subtitleIdx,
                        externalSubtitles = externals,
                        subtitlePid = local?.subtitlePid,
                        bluRayMenu = bluRayMenu && (iso || disc == DiscFormat.BluRay),
                    ),
                )
                val reporter = EmbyPlaybackReporter(client, session, item.id, source.id, info.playSessionId, runTimeTicks)
                val languages = TrackPreference.carried(source, tracks, audioLanguage, subtitleLanguage)
                return PreparedPlayback(
                    launch, reporter, attemptStartMs, runTimeTicks?.let(::ticksToMs), local, TrackLanguages(
                        if (picked.audio == null && audioLanguage != TrackPreference.SERVER) audioLanguage else languages.audio,
                        if (picked.subtitle == null && subtitleLanguage != TrackPreference.SERVER) subtitleLanguage else languages.subtitle),
                    retryWithRelay = if (!relayed && transport == Override.Auto && relay != null) ({ resumeMs ->
                        check(retryUsed.compareAndSet(false, true)) { "Relay retry already used" }
                        build(true, resumeMs)
                    }) else null,
                    statusPaths = setOfNotNull(url, local?.uri),
                    releaseRelay = { relayUrl?.let { relay?.unregister(it) } },
                    selection = PlaybackSelection.capture(source, picked),
                    version = if (media != null) source.forDisplayCache() else source,
                    disc = disc,
                    relaysRequiredHeaders = media?.requiresHeaders == true,
                    relayFailure = relayFailure::get,
                )
            } catch (e: Exception) {
                relayUrl?.let { relay?.unregister(it) }
                throw e
            }
        }
        // The system player cannot use the proxy: a proxied line plays through the relay, which can.
        val viaProxy = relay != null && proxied(directUrl)
        if (viaProxy) ZLog.i(TAG, "line goes through the proxy; playing through the local relay")
        val quarkDisc = relay != null && iso && transport == Override.Auto && quarkProxy
        return build(quarkDisc || usesRelay(caps.get(session.capsKey)) || viaProxy || needsIsoAlias || media?.requiresHeaders == true)
    }

    /**
     * Applies what is known about the server's streams, probing once per server (re-checked weekly):
     * the path prefix under which Range works. Only URLs on the server's own host are rewritten.
     */
    private suspend fun checkedUrl(session: ServerSession, serverUrl: String): String {
        if (!StreamUrls.canAdjust(session.baseUrl, serverUrl)) return serverUrl
        var url = serverUrl
        val key = session.capsKey
        var known = caps.get(key)
        if (known.streamStale(now())) {
            val check = probe.check(url, client.identity(session).userAgent, morePlay = caps.isMorePlay(session))
            if (check != null) {
                known = caps.update(key) {
                    it.copy(rangePrefix = check.rangePrefix, redirects = check.redirect != null, streamCheckedAt = now())
                }
                ZLog.i(TAG, "server $key: range prefix '${check.rangePrefix}', redirects=${check.redirect != null}")
            }
        }
        val prefix = known.rangePrefix
        if (prefix != null && url.toHttpUrlOrNull()?.host == session.baseUrl.toHttpUrlOrNull()?.host && StreamUrls.prefixOf(url) != prefix) {
            url = StreamUrls.withPrefix(url, prefix)
        }
        return url
    }

    /**
     * 弹幕 for the player's second subtitle (danmu design: 播放器字幕): the comments as ASS beside the
     * .strm under the fixed 弹幕 name, next to the chosen subtitle. Nothing is merged: the main subtitle
     * is chosen as always (an external one by PID, an embedded one by index) and the user picks 弹幕
     * in 字幕2 once (an app cannot switch the second subtitle on, danmu2ass research §5). Null, and the
     * usual path, when the comments are not there in time or the 弹幕 file cannot be written.
     */
    private suspend fun danmuSession(
        session: ServerSession, item: BaseItemDto, source: MediaSourceInfo, tracks: TrackChoice,
        url: String, danmu: DanmuSubtitle, localStrm: LocalStrmPreparer,
    ): LocalStrmSession? {
        val comments = if (danmu.waitMs == null) danmu.comments() else withTimeoutOrNull(danmu.waitMs) { danmu.comments() }
        if (comments.isNullOrEmpty()) {
            ZLog.i(TAG, "弹幕 subtitle skipped: ${if (comments == null) "no comments within ${danmu.waitMs}ms" else "no comments"}")
            return null
        }
        val wanted = ZidooTracks.wantedSubtitle(source, tracks.subtitle)
        val external = source.mediaStreams.firstOrNull { it.index == wanted && LocalStrm.supports(it) }
        val main = external?.let { stream ->
            stream to (StreamUrls.subtitle(session.baseUrl, item.id, source, stream, session.accessToken) ?: throw SubtitlePrepareException("字幕没有下载地址"))
        }
        // The version that plays decides the pace: a film at 23.976 fps crosses slower (danmu design).
        val config = danmu.config.forFrameRate(app.zmby.danmu.DanmuAss.frameRate(source.mediaStreams))
        val ass = withContext(Dispatchers.Default) {
            app.zmby.danmu.DanmuAss.bytes(app.zmby.danmu.DanmuAssFonts.build(app.zmby.danmu.DanmuAss.items(comments), config))
        }
        return try {
            localStrm.prepareDanmu(url, main, ass).also {
                ZLog.i(TAG, "弹幕 subtitle: ${comments.size} comments -> ${it.extras.joinToString { f -> f.path }}; main ${external?.let { s -> "external ${s.index}, pid ${it.subtitlePid}" } ?: "by index"}")
            }
        } catch (e: DanmuWriteException) {
            // A failing chosen subtitle is a SubtitlePrepareException and goes up: the same choice as without 弹幕.
            ZLog.w(TAG, "弹幕 subtitle not written; playing without it", e)
            null
        }
    }

    private fun externalSubtitles(session: ServerSession, item: BaseItemDto, source: MediaSourceInfo): List<ExternalSubtitle> {
        val base = source.fileName?.substringBeforeLast('.') ?: item.name ?: "subtitle"
        return ZidooTracks.externalSubtitles(source).mapNotNull { s ->
            val url = StreamUrls.subtitle(session.baseUrl, item.id, source, s, session.accessToken) ?: return@mapNotNull null
            val name = s.title?.takeIf { it.isNotBlank() } ?: s.displayTitle ?: s.language ?: "字幕 ${s.index}"
            val lang = s.language?.takeIf { it.isNotBlank() }?.let { ".$it" }.orEmpty()
            ExternalSubtitle(url, name, "$base$lang.${s.index}.${StreamUrls.subtitleExtension(s.codec)}")
        }
    }

    companion object {
        private const val TAG = "Play"

        /** Fixed choices are authoritative; automatic playback always starts direct. */
        fun usesRelay(caps: ServerCaps): Boolean = caps.relay == Override.On

    }
}

/**
 * The version the user picked, else the first source the server will hand out unchanged. A picked
 * version that the server no longer offers is an error: silently playing another version (another
 * cut, another quality, possibly another film) is worse than saying so.
 */
fun chooseSource(sources: List<MediaSourceInfo>, preferredId: String? = null): MediaSourceInfo {
    if (preferredId != null) {
        return sources.firstOrNull { it.id == preferredId }
            ?: throw EmbyException("所选版本已不在服务器上（$preferredId）")
    }
    return sources.firstOrNull { it.supportsDirectPlay || it.supportsDirectStream }
        ?: sources.firstOrNull()
        ?: throw EmbyException("没有可直接播放的片源")
}

fun subtitleSearchTitle(item: BaseItemDto): String? = when {
    item.type == "Episode" && !item.seriesName.isNullOrBlank() -> {
        val s = item.parentIndexNumber
        val e = item.indexNumber
        if (s != null && e != null) "%s S%02dE%02d".format(item.seriesName, s, e) else item.seriesName
    }
    item.productionYear != null && !item.name.isNullOrBlank() -> "${item.name} ${item.productionYear}"
    else -> item.name
}
