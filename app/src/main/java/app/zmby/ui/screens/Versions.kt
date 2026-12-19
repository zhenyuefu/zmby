package app.zmby.ui.screens

import app.zmby.media.discEpisodes

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableIntStateOf
import app.zmby.data.SourceFeature
import app.zmby.ui.userMessage
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusGroup
import app.zmby.log.ZLog
import kotlinx.coroutines.android.awaitFrame
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import app.zmby.data.ServerStatus
import app.zmby.emby.BaseItemDto
import app.zmby.emby.MediaSourceInfo
import app.zmby.media.KeyValue
import app.zmby.media.QualityTier
import app.zmby.media.TrackRow
import app.zmby.media.audioRows
import app.zmby.media.episodeCode
import app.zmby.media.fileRows
import app.zmby.media.formatClock
import app.zmby.media.formatDuration
import app.zmby.media.formatSize
import app.zmby.media.isProbed
import app.zmby.media.qualityTier
import app.zmby.media.subtitleRows
import app.zmby.media.versionBadges
import app.zmby.media.DiscFormat
import app.zmby.media.discFormat
import app.zmby.media.supportsBluRayMenu
import app.zmby.media.versionOrder
import app.zmby.media.versionTitle
import app.zmby.playback.TrackChoice
import app.zmby.playback.TrackPreference
import app.zmby.ui.Nav
import app.zmby.ui.LocalNavEntry
import app.zmby.ui.components.BackdropLayer
import app.zmby.ui.components.BackdropProvider
import app.zmby.ui.components.Badge
import app.zmby.ui.components.Focusable
import app.zmby.ui.components.Icon
import app.zmby.ui.components.KeyCap
import app.zmby.ui.components.StatusPill
import app.zmby.ui.components.Glyph
import app.zmby.ui.components.HealthDot
import app.zmby.ui.components.RowTitle
import app.zmby.ui.components.Scrims
import app.zmby.ui.components.Segment
import app.zmby.ui.components.SegmentedWell
import app.zmby.ui.components.SelectableRow
import app.zmby.ui.components.TitleLogo
import app.zmby.ui.components.detailGlass
import app.zmby.ui.components.secondaryText
import app.zmby.ui.play
import app.zmby.ui.rememberInitialFocus
import app.zmby.ui.rememberResumeTick
import app.zmby.ui.rememberRetained
import app.zmby.ui.resumeMsOf
import app.zmby.ui.theme.detailCardScrollBoundary
import app.zmby.ui.theme.detailCardScrollSpec
import app.zmby.ui.theme.Mono
import app.zmby.ui.theme.Z
import app.zmby.zidoo.ZidooIntents
import app.zmby.zidoo.ZidooPlayer
import app.zmby.zidoo.ZidooTracks
import app.zmby.zmby
import kotlinx.coroutines.launch
import app.zmby.aggregate.Confidence
import app.zmby.aggregate.Keys
import app.zmby.aggregate.ServerVersions
import app.zmby.aggregate.FailureTracker
import app.zmby.aggregate.VersionFacts
import app.zmby.aggregate.VersionPrefs
import app.zmby.aggregate.VersionRanker
import app.zmby.aggregate.VersionMarks
import app.zmby.aggregate.versionPrefs
import app.zmby.aggregate.versionPrefsFlow
import app.zmby.data.ServerItem
import app.zmby.ui.components.Health

/** One playable version: a media source of an item on a server. */
data class Version(val server: ServerStatus, val item: BaseItemDto, val source: MediaSourceInfo, val canonicalEpisode: app.zmby.catalog.CatalogEpisode? = null) {
    val key: String get() = "${server.id}:${item.id}:${source.id}"
    val tier: QualityTier get() = qualityTier(source)
    val ref: ServerItem get() = ServerItem(server.id, item)
}

internal fun sourceNumberNote(v: Version): String? {
    val ep = v.canonicalEpisode ?: return null
    if (v.item.parentIndexNumber == ep.season && (v.item.indexNumber == ep.number ||
            ep.number?.let { v.item.discEpisodes?.contains(it) } == true)) return null
    val target = ep.number?.let { "第 ${ep.season} 季第 $it 集" } ?: ep.title
    val source = v.item.indexNumber?.let { e -> v.item.parentIndexNumber?.let { "第 $it 季第 $e 集" } ?: "第 $e 集" } ?: "编号缺失"
    return "片源：$source · 目录：$target"
}

internal fun uniqueVersions(versions: List<Version>): List<Version> = versions.distinctBy { it.key }

internal fun versionFacts(v: Version) = VersionFacts(v.server.id, v.server.order, v.server.health != Health.Off, v.server.latencyMs, v.source)

internal fun versionMarks(versions: List<Version>, prefs: VersionPrefs): Map<String, VersionMarks> {
    val byFacts = VersionRanker.marks(versions.map(::versionFacts), prefs)
    return versions.associate { v -> v.key to (byFacts[v.server.id to v.source.id] ?: VersionMarks()) }
}

/** The ranking settings as they are now; recomposes when any of them changes. */
@Composable
internal fun rememberVersionPrefs(): VersionPrefs {
    val settings = LocalContext.current.zmby.settings
    val flow = remember(settings) { settings.versionPrefsFlow() }
    return flow.collectAsState(remember(settings) { settings.versionPrefs() }).value
}

/** One server's card in 版本: only servers that have a playable version get one. */
data class VersionGroup(
    val server: ServerStatus,
    val versions: List<Version>,
    /** 「当前服务器」 or the match reason. */
    val note: String,
    /** Matched on title and year only (可能匹配): shown and playable, but never written to. */
    val possible: Boolean = false,
)

/**
 * The versions of the work on screen, across servers, as they come in. Servers that failed, timed
 * out or are paused get no card ([unresponsive], retried with [retry]); servers without the work
 * or the episode simply have none.
 */
class VersionsState(
    val groups: List<VersionGroup>,
    val searching: Int,
    val default: Version?,
    val unresponsive: List<String> = emptyList(),
    val retry: () -> Unit = {},
    /** Every version in default-version order (VersionRanker): what 播放失败自动换源 tries in turn. */
    val ordered: List<Version> = emptyList(),
    val refresh: () -> Unit = {},
    /** IMAX, 超过码率上限 and below the wanted resolution, by [Version.key] (ui-spec §2.22). */
    val marks: Map<String, VersionMarks> = emptyMap(),
) {
    val all: List<Version> get() = groups.flatMap { it.versions }

    /** The versions to fall back on when [chosen] (null: the default) fails to start. */
    fun alternatesTo(chosen: Version?): List<app.zmby.playback.Alternate> {
        val first = chosen ?: default
        if (first?.item?.seriesDisc != null) return emptyList()
        return ordered.filter { first == null || it.key != first.key && it.item.rangeEnd == first.item.rangeEnd &&
            (first.item.rangeEnd == null || it.item.indexNumber == first.item.indexNumber) }
            .take(MAX_ALTERNATES)
            .map { app.zmby.playback.Alternate(it.server.id, it.item, it.source.id, "${it.server.name} · ${versionTitle(it.source)}") }
    }

    /** Every copy matched for certain (one per server item, no 可能匹配), for 观看进度回写. */
    val copies: List<ServerItem> get() = groups.filterNot { it.possible }.flatMap { g -> g.versions.map { it.ref } }.distinctBy { it.key }

    private companion object { const val MAX_ALTERNATES = 6 }
    /** Items of this work on other servers (for favourites). */
    val instances: List<ServerItem> get() = groups.mapNotNull { g -> g.versions.firstOrNull()?.ref }
}

/**
 * Looks up [item] (an episode with its [series]) on the other aggregating servers and keeps the
 * groups in server priority order, the open server first; results fill in as servers answer.
 */
@Composable
internal fun rememberVersions(
    server: String,
    item: BaseItemDto,
    series: BaseItemDto? = null,
    lookUp: Boolean = true,
    /** Last visit's cards (local first), shown for a server until this lookup answers for it. */
    cached: Map<String, ServerVersions.Found> = emptyMap(),
    /** The work on screen, under which found cards are kept for next time. */
    forKey: String? = null,
    onRefresh: (() -> Unit)? = null,
): VersionsState {
    val app = LocalContext.current.zmby
    val scope = rememberCoroutineScope()
    // The lookup, retries and ranking live in a holder off the main thread (performance plan R2).
    val lookup = remember(app, scope) { ServerVersionLookup(app, scope) }
    lookup.onRefresh = onRefresh
    val input = ServerVersionLookup.Input(server, item, series, lookUp, cached, forKey)
    SideEffect { lookup.update(input) }
    val tagged by lookup.state.collectAsStateWithLifecycle()
    // Until the holder has caught up with another item, its versions are worked out here once.
    return tagged?.takeIf { it.identity == input.identity }?.value ?: remember(input.identity) { lookup.computeNow(input) }
}

/**
 * The version cards (aggregation spec, 只显示有资源的服务器): the open server first when it has
 * sources, then every other server in priority order that found a playable version. Servers without
 * the work or the episode get nothing; failed, timed-out and paused ones get no card either but are
 * returned as unresponsive (「n 台未响应」).
 */
internal fun versionCards(
    self: ServerStatus?,
    item: BaseItemDto,
    others: List<ServerStatus>,
    results: Map<String, ServerVersions>,
    /** Last visit's cards: shown until this lookup answers, and kept when it fails (the page is not cleared). */
    cached: Map<String, ServerVersions.Found> = emptyMap(),
    extraDiscs: List<BaseItemDto> = emptyList(),
): Pair<List<VersionGroup>, List<String>> {
    val groups = mutableListOf<VersionGroup>()
    if (self != null) {
        val local = (listOf(item) + extraDiscs).flatMap { copy ->
            copy.mediaSources.filterNot { it.loadingResource }.sortedWith(versionOrder).map { Version(self, copy, it) }
        }
        if (local.isNotEmpty()) groups += VersionGroup(self, uniqueVersions(local), "当前服务器")
    }
    val unresponsive = mutableListOf<String>()
    fun card(s: ServerStatus, r: ServerVersions.Found) {
        val sources = r.sources.filterNot { it.loadingResource }
        if (sources.isEmpty()) return
        val note = r.verdict.reason + if (r.verdict.confidence == Confidence.Possible) " · 可能匹配" else ""
        groups += VersionGroup(s, uniqueVersions(sources.sortedWith(versionOrder).map { Version(s, r.item, it) }), note,
            possible = r.verdict.confidence != Confidence.Strong)
    }
    for (s in others) {
        when (val r = results[s.id]) {
            is ServerVersions.Found -> card(s, r)
            is ServerVersions.Failed, is ServerVersions.Skipped -> {
                unresponsive += s.id
                cached[s.id]?.let { card(s, it) }
            }
            null -> cached[s.id]?.let { card(s, it) }
            is ServerVersions.Missing, is ServerVersions.NotFound -> Unit
        }
    }
    return groups to unresponsive
}

/** The work key of an episode is its series' key plus season and episode. */
/** 版本's refresh pill (ui-spec §2.15): 刷新, 刷新中… after a press until the lookup settles, or 「n 台未响应 · 重试」. */
internal enum class RefreshState {
    Idle, Refreshing, Unresponsive;

    fun label(unresponsive: Int): String = when (this) {
        Idle -> "刷新"
        Refreshing -> "刷新中…"
        Unresponsive -> "$unresponsive 台未响应 · 重试"
    }
}

internal fun refreshState(refreshing: Boolean, searching: Int, unresponsive: Int): RefreshState = when {
    refreshing && searching > 0 || refreshing && unresponsive == 0 -> RefreshState.Refreshing
    unresponsive > 0 && searching == 0 -> RefreshState.Unresponsive
    else -> RefreshState.Idle
}

/** 「长按 [↑] 剧集　长按 [↓] 音轨与字幕」 with key caps; nothing when there is no neighbour. */
@Composable
internal fun HoldHintRow(hold: HoldHint) {
    if (hold.up == null && hold.down == null) return
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val hint = Color.White.copy(alpha = 0.68f)
        hold.up?.let { Text("长按", fontSize = 17.sp, color = hint); KeyCap("↑"); Text(it, fontSize = 17.sp, color = hint) }
        if (hold.up != null && hold.down != null) Spacer(Modifier.width(10.dp))
        hold.down?.let { Text("长按", fontSize = 17.sp, color = hint); KeyCap("↓"); Text(it, fontSize = 17.sp, color = hint) }
    }
}

internal fun episodeSuffix(item: BaseItemDto): String =
    item.seriesDisc?.let { ":${it.key}" } ?: if (item.type == "Episode") ":s%02d:e%02d".format(item.parentIndexNumber ?: 0, item.indexNumber ?: 0) + (item.rangeEnd?.let { "-$it" } ?: "") else ""

/**
 * 版本: quality segments with their counts (empty tiers hidden), then one card per server. OK on a
 * version selects it (✓); OK on the selected one plays it. The cards below show the focused version
 * while focus is on the cards and the selected one otherwise, so its tracks can be reached.
 */
@Composable
internal fun VersionSection(
    state: VersionsState,
    selected: Version?,
    onSelect: (Version) -> Unit,
    /** The focused version while focus is on the cards, null once it leaves them. */
    onPreview: (Version?) -> Unit,
    onPlay: (Version, Boolean) -> Unit,
    /** Where Down from the cards goes (the first track row), once the cards below show the selected version again. */
    downTarget: FocusRequester? = null,
    /** The block's default element (ui-spec §2.14): the selected version's row, else the first shown. */
    entry: FocusRequester? = null,
    /** Where holding ↑ and ↓ goes from here (the neighbouring blocks). */
    hold: HoldHint = HoldHint(null, null),
) {
    val app = LocalContext.current.zmby
    val scope = rememberCoroutineScope()
    val knownDiscs by app.preparer.discFormats.collectAsStateWithLifecycle()
    LaunchedEffect(selected?.key, selected?.source, selected?.server?.config?.lineId) {
        kotlinx.coroutines.delay(450)
        if (selected != null) app.registry.session(selected.server.id)?.let { session ->
            try {
                app.preparer.inspectSelectedDisc(session, selected.item.id, selected.source)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { ZLog.d("Versions", "disc lookup unavailable: ${e.javaClass.simpleName}") }
        }
    }
    val versions = state.all
    val tiers = QualityTier.entries.filter { t -> versions.any { it.tier == t } }
    var tier by remember(selected?.tier) { mutableStateOf(selected?.tier ?: tiers.firstOrNull() ?: QualityTier.OTHER) }
    if (tier !in tiers && tiers.isNotEmpty()) tier = tiers.first()
    Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
        // One card per server, in server order; versions on the same server stack inside it.
        val cards = state.groups.mapNotNull { g -> g.copy(versions = g.versions.filter { it.tier == tier }).takeIf { it.versions.isNotEmpty() } }
        // 版本 → 画质 → 查找状态 → (hold hints) → 刷新 (SeriesVersions.dc.html).
        var refreshing by remember { mutableStateOf(false) }
        LaunchedEffect(refreshing, state.searching > 0) {
            if (refreshing && state.searching == 0) { kotlinx.coroutines.delay(400); refreshing = false }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 80.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(22.dp)) {
            RowTitle("版本")
            if (tiers.isNotEmpty()) {
                SegmentedWell(
                    items = tiers.map { t -> Segment(t.label, versions.count { it.tier == t }.toString()) },
                    selected = tiers.indexOf(tier).coerceAtLeast(0),
                    onSelect = { tier = tiers[it] },
                    labelPrefix = "画质",
                )
            }
            if (state.searching > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    HealthDot(Health.Warn, size = 10.dp)
                    Text("还在查找 ${state.searching} 台", fontSize = 19.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1)
                }
            }
            Spacer(Modifier.weight(1f))
            HoldHintRow(hold)
            // One pill whose content changes, so focus stays on it when 重试 turns into 刷新.
            val r = refreshState(refreshing, state.searching, state.unresponsive.size)
            StatusPill(r.label(state.unresponsive.size), {
                if (r == RefreshState.Unresponsive) state.retry() else { refreshing = true; state.refresh() }
            }, glyph = Glyph.Refresh, busy = r == RefreshState.Refreshing, warn = r == RefreshState.Unresponsive, focusKey = "versions:refresh",
                // Without a version card the pill is what entering the block lands on (it sits far right).
                modifier = if (cards.isEmpty() && entry != null) Modifier.focusRequester(entry) else Modifier)
        }
        val selectedGroup = cards.indexOfFirst { g -> g.versions.any { it.key == selected?.key } }.coerceAtLeast(0)
        val cardScroll = rememberRetained("versionCardsScroll", tier) { LazyListState(selectedGroup) }
        var cardsFocused by remember { mutableStateOf(false) }
        val focusMemory = LocalNavEntry.current?.focus
        LaunchedEffect(cards.map { it.server.id }, selectedGroup) {
            if (cards.isNotEmpty() && !cardsFocused && focusMemory?.restorePending != true &&
                cardScroll.layoutInfo.visibleItemsInfo.none { it.index == selectedGroup }) {
                // A hand-picked version can belong to the last server, outside the composed row.
                // Compose that card before its entry requester is used by the section handoff.
                cardScroll.scrollToItem(selectedGroup)
            }
        }
        LazyRow(
            state = cardScroll,
            modifier = Modifier
                .onFocusChanged { cardsFocused = it.hasFocus; if (!it.hasFocus) onPreview(null) }
                .focusProperties {
                    onExit = {
                        when (requestedFocusDirection) {
                            // A row: Left/Right at either end stay put (see horizontalRow).
                            FocusDirection.Left, FocusDirection.Right -> cancelFocusChange()
                            // The cards below change with the version, so the search has to wait for them.
                            FocusDirection.Down -> if (downTarget != null) {
                                cancelFocusChange()
                                onPreview(null)
                                scope.launch {
                                    awaitFrame()
                                    if (runCatching { downTarget.requestFocus() }.getOrDefault(false) != true) ZLog.d("Focus", "no track row to enter")
                                }
                            }
                            else -> Unit
                        }
                    }
                }
                .focusGroup(),
            contentPadding = PaddingValues(horizontal = 80.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.Top,
        ) {
            val entryVersion = cards.flatMap { it.versions }.let { shown -> shown.firstOrNull { it.key == selected?.key } ?: shown.firstOrNull() }
            items(cards, key = { it.server.id }, contentType = { "server" }) { group ->
                ServerVersionCard(
                    group,
                    entry = entry?.takeIf { entryVersion != null && entryVersion in group.versions }?.let { r -> { v: Version -> if (v == entryVersion) r else null } },
                    isDefault = { it.key == state.default?.key },
                    marks = { state.marks[it.key] ?: VersionMarks() },
                    isSelected = { it.key == selected?.key },
                    onFocusVersion = { v -> onPreview(v) },
                    onSelect = onSelect,
                    onPlay = onPlay,
                    knownDiscs = knownDiscs,
                    onLine = { lineId -> app.registry.selectLine(group.server.id, lineId) },
                    modifier = Modifier.width(CARD_WIDTH).height(560.dp),
                )
            }
        }
    }
}

private val CARD_WIDTH = 560.dp
private val CardShape = RoundedCornerShape(28.dp)

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ServerVersionCard(
    group: VersionGroup,
    entry: ((Version) -> FocusRequester?)?,
    isDefault: (Version) -> Boolean,
    marks: (Version) -> VersionMarks,
    isSelected: (Version) -> Boolean,
    onFocusVersion: (Version) -> Unit,
    onSelect: (Version) -> Unit,
    onPlay: (Version, Boolean) -> Unit,
    knownDiscs: Map<String, DiscFormat>,
    onLine: (String) -> Unit,
    modifier: Modifier,
) {
    val server = group.server
    Column(modifier.detailGlass(CardShape).padding(22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ServerCardHead(server, "${group.versions.size} 个版本", group.note)
        // 线路 · 延迟: switching changes the server's line everywhere; timed-out lines stay selectable.
        val lines = server.config.lines
        SegmentedWell(
            items = lines.map { l ->
                val measured = l.id in server.lineLatency
                val ms = server.lineLatency[l.id]
                Segment("${l.name} · ${if (!measured) "未测" else ms?.let { "$it ms" } ?: "超时"}", dim = measured && ms == null)
            },
            selected = lines.indexOfFirst { it.id == server.config.lineId }.coerceAtLeast(0),
            onSelect = { i -> onLine(lines[i].id) },
            selectOnFocus = false,
            equalWidths = true,
            segHeight = 44.dp,
            fontSize = 17,
            horizontalPadding = 12.dp,
            labelPrefix = "线路",
            focusKeyPrefix = "line:${server.id}",
            modifier = Modifier.fillMaxWidth(),
        )
        val selectedIndex = group.versions.indexOfFirst(isSelected).coerceAtLeast(0)
        val rows = rememberRetained("versionRows:${server.id}") { LazyListState(selectedIndex) }
        var rowsFocused by remember { mutableStateOf(false) }
        LaunchedEffect(group.versions.map { it.key }, selectedIndex) {
            if (!rowsFocused && rows.layoutInfo.visibleItemsInfo.none { it.index == selectedIndex }) rows.scrollToItem(selectedIndex)
        }
        Box(Modifier.weight(1f).fillMaxWidth().nestedScroll(detailCardScrollBoundary)) {
            @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides detailCardScrollSpec) {
                LazyColumn(state = rows, modifier = Modifier.fillMaxSize().padding(end = 12.dp)
                    .onFocusChanged { rowsFocused = it.hasFocus }
                    .focusProperties { onExit = { if (requestedFocusDirection == FocusDirection.Down) cancelFocusChange() } }
                    .focusGroup(), contentPadding = PaddingValues(4.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(group.versions, key = { it.key }, contentType = { "version" }) { v ->
                        VersionTile(
                            v, marks(v), discFormat(v.source) ?: knownDiscs[v.key] ?: DiscFormat.BluRay.takeIf { v.item.seriesDisc != null }, isSelected(v), isDefault(v),
                            lastInCard = v.key == group.versions.last().key,
                            entry = entry?.invoke(v), onFocus = { onFocusVersion(v) },
                            onClick = { if (isSelected(v)) onPlay(v, false) else onSelect(v) },
                            onMenu = { onPlay(v, true) },
                        )
                    }
                }
            }
            ListScrollIndicator(rows)
        }
    }
}

/** Keep the primary focus node when a selected version opens its playback actions, including after a probe. */
@Composable
private fun VersionTile(
    v: Version, mark: VersionMarks, disc: DiscFormat?, selected: Boolean, isDefault: Boolean, lastInCard: Boolean,
    entry: FocusRequester?, onFocus: () -> Unit, onClick: () -> Unit, onMenu: () -> Unit,
) {
    val expanded = selected && disc.supportsBluRayMenu()
    val primary = if (disc == DiscFormat.Iso && v.item.discEpisodes != null) "播放本集" else "播放正片"
    val shape = RoundedCornerShape(18.dp)
    val frame = if (expanded) Modifier
        .alpha(if (mark.belowResolution) 0.58f else 1f)
        .background(Z.tile, shape)
        .border(2.dp, Color.White.copy(alpha = 0.7f), shape)
        .padding(horizontal = 6.dp, vertical = 4.dp) else Modifier
    Column(Modifier.fillMaxWidth().then(frame).sectionEdge(down = lastInCard)) {
        if (expanded) {
            VersionMetadata(v, mark, disc, isDefault, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp))
            Spacer(Modifier.fillMaxWidth().height(1.dp).background(Color.White.copy(alpha = 0.15f)))
            Spacer(Modifier.height(4.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val versionLabel = "${v.server.name} ${versionTitle(v.source)}"
            SelectableRow(
                onClick = onClick, modifier = Modifier.weight(1f).then(entry?.let { Modifier.focusRequester(it) } ?: Modifier),
                tile = !expanded, selected = selected && !expanded, selectedRing = true, showCheck = false,
                dimmed = !expanded && mark.belowResolution, radius = if (expanded) 9.dp else 18.dp,
                padding = if (expanded) PaddingValues(0.dp) else PaddingValues(horizontal = 18.dp, vertical = 14.dp),
                label = if (expanded) "$versionLabel $primary" else versionLabel,
                focusKey = "version:${v.key}", onFocus = onFocus,
            ) {
                if (expanded) DiscActionLabel(Glyph.Play, primary)
                else VersionMetadata(v, mark, disc, isDefault, Modifier.weight(1f))
            }
            if (expanded) {
                Spacer(Modifier.width(1.dp).height(18.dp).background(Color.White.copy(alpha = 0.22f)))
                SelectableRow(
                    onClick = onMenu, modifier = Modifier.weight(1f), showCheck = false, radius = 9.dp,
                    padding = PaddingValues(0.dp), label = "$versionLabel 蓝光导航",
                    focusKey = "version-menu:${v.key}", onFocus = onFocus,
                ) { DiscActionLabel(Glyph.Disc, "蓝光导航") }
            }
        }
    }
}

@Composable
private fun DiscActionLabel(glyph: Glyph, text: String) {
    Row(Modifier.fillMaxWidth().height(46.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp, Alignment.CenterHorizontally)) {
        Icon(glyph, size = 20.dp)
        Text(text, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VersionMetadata(v: Version, mark: VersionMarks, disc: DiscFormat?, isDefault: Boolean, modifier: Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(versionTitle(v.source), fontSize = 22.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (isDefault) Badge("默认", fill = true)
                disc?.let { Badge(it.badge, fill = true) }
                if (mark.imax) Badge("IMAX", fill = true)
            }
            formatSize(v.source.size)?.let { Text(it, fontSize = 17.sp, color = secondaryText()) }
        }
        val badges = remember(v.source, v.item.episodeNumbers, v.item.seriesDisc) {
            val span = v.item.seriesDisc?.label ?: v.item.rangeEnd?.let { "含第 ${v.item.episodeNumbers} 集" }
            versionBadges(v.source) + listOfNotNull(span)
        }
        if (badges.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                badges.forEach { Badge(it) }
            }
        }
        if (mark.overCap) Text("超过码率上限", fontSize = 15.sp, color = secondaryText(), maxLines = 1)
        sourceNumberNote(v)?.let { Text(it, fontSize = 15.sp, color = secondaryText(), maxLines = 2, overflow = TextOverflow.Ellipsis) }
    }
}

@Composable
internal fun ServerCardHead(server: ServerStatus, trailing: String, note: String? = null) {
    Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HealthDot(server.health)
                Text(server.name, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(trailing, fontSize = 17.sp, color = Z.textSecondary)
        }
        // 匹配理由: why this server's copy is taken for the same work.
        if (!note.isNullOrBlank()) Text(note, fontSize = 16.sp, color = Z.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 24.dp))
    }
}

/** The tracks that will play for a version, and the external subtitles the player cannot show. */
data class EffectiveTracks(val audio: Int?, val subtitle: Int?, val unusable: Set<Int>)

/**
 * What will play: the pick, else the language preference, else the server's default for this user,
 * else the file's default track (the preparer applies the same TrackPreference).
 */
@Composable
internal fun rememberEffectiveTracks(v: Version, choice: TrackChoice): EffectiveTracks {
    val context = LocalContext.current
    // com.zidoo.player gets an external subtitle as a downloaded file, which works for SRT/ASS/SSA only.
    val player = remember { ZidooIntents.installedPlayer(context) }
    val unusable = remember(v.source, player) {
        v.source.subtitleStreams.filter { it.isExternal && player?.supportsExternal(it.codec) == false }.map { it.index }.toSet()
    }
    val settings = context.zmby.settings
    val audioLanguage by settings.audioLanguage.flow.collectAsStateWithLifecycle()
    val subtitleLanguage by settings.subtitleLanguage.flow.collectAsStateWithLifecycle()
    val styled by settings.preferStyledSubtitles.flow.collectAsStateWithLifecycle()
    val audio = remember(v.source) { audioRows(v.source) }
    val effective = remember(v.source, choice, audioLanguage, subtitleLanguage, v.item.originalLanguage, styled) {
        TrackPreference.choose(v.source, choice, audioLanguage, subtitleLanguage, v.item.originalLanguage, styled)
    }
    val audioOn = effective.audio ?: v.source.defaultAudioStreamIndex ?: audio.firstOrNull { it.tag == "默认" }?.embyIndex ?: audio.firstOrNull()?.embyIndex
    val subOn = (effective.subtitle ?: v.source.defaultSubtitleStreamIndex?.takeIf { it >= 0 } ?: ZidooTracks.SUBTITLE_OFF)
        .takeIf { idx -> idx !in unusable }
    return EffectiveTracks(audioOn, subOn, unusable)
}

/** Only the chosen version can warm playback data. Passing focus over a card is not a selection. */
@Composable
internal fun DetailPrefetch(selected: Version?, tracks: TrackChoice) {
    val app = LocalContext.current.zmby
    val enabled by app.settings.detailPrefetch.flow.collectAsStateWithLifecycle()
    if (!enabled || selected == null) return
    LaunchedEffect(selected.key, selected.source, selected.server.config.lineId, tracks.subtitle) {
        kotlinx.coroutines.delay(800)
        withContext(Dispatchers.IO) {
            val id = selected.server.id
            val session = app.registry.session(id) ?: return@withContext
            if (ZidooIntents.installedPlayer(app)?.subtitles == ZidooPlayer.SubtitleDelivery.LocalStrm) {
                try {
                    app.preparer.prefetchSubtitle(session, selected.item, selected.source, tracks,
                        app.settings.subtitleLanguage.value, app.settings.preferStyledSubtitles.value)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { ZLog.d("Versions", "subtitle warmup unavailable") }
            }
            val endpoint = app.danmuEndpoint()
            if (app.settings.danmu.value && endpoint.enabled) {
                try {
                    val query = app.danmuQueries.query(id, selected.item)
                    app.danmu.load(endpoint, "$id:${selected.item.id}", selected.item, app.settings.danmuRows.value, query, app.danmuQueries::enrich)
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { ZLog.d("Versions", "comment warmup unavailable") }
            }
        }
    }
}

/** 音轨与字幕: audio, subtitle and file cards for one version (columns 1 : 1 : 1.2). */
@Composable
internal fun TrackSection(v: Version, chapters: Int, runtimeTicks: Long?, choice: TrackChoice, entry: FocusRequester? = null, hold: HoldHint = HoldHint(null, null), onChoice: (TrackChoice) -> Unit) {
    val tracks = rememberEffectiveTracks(v, choice)
    val unusable = tracks.unusable
    val audio = remember(v.source) { audioRows(v.source) }
    val subs = remember(v.source) { subtitleRows(v.source) }
    val probed = isProbed(v.source)
    val audioOn = tracks.audio
    val subOn = tracks.subtitle
    val subRows = remember(subs) { if (subs.isEmpty()) subs else listOf(TrackRow(0, "关闭", "", null, ZidooTracks.SUBTITLE_OFF)) + subs }
    val file = remember(v.source, chapters, runtimeTicks, v.server.name, v.server.lineName) {
        fileRows(v.source, chapters, runtimeTicks) + KeyValue("服务器", "${v.server.name} · ${v.server.lineName}")
    }
    Column(Modifier.padding(horizontal = 80.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RowTitle("音轨与字幕")
            Spacer(Modifier.weight(1f))
            HoldHintRow(hold)
        }
        // Measure the file card once, then give both lazy track lists exactly that height.
        // Intrinsic sizing cannot be used with lazy lists, and measuring all tracks defeats laziness.
        Layout(modifier = Modifier.fillMaxWidth(), content = {
            Column(Modifier.detailGlass(CardShape).padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TrackList("音轨", audio, twoLine = true, probed = probed, selected = audioOn, keyPrefix = "audio:${v.key}", entry = entry) { r ->
                    onChoice(choice.copy(audio = r.embyIndex))
                }
            }
            Column(Modifier.detailGlass(CardShape).padding(24.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                TrackList("字幕", subRows, twoLine = false, probed = probed, selected = subOn, keyPrefix = "sub:${v.key}", unusable = unusable, entry = entry.takeIf { audio.isEmpty() }) { r ->
                    onChoice(choice.copy(subtitle = r.embyIndex))
                }
            }
            FileCard(
                v,
                file,
                if (entry != null && audio.isEmpty() && subRows.isEmpty()) Modifier.focusRequester(entry) else Modifier,
            )
        }) { measurables, constraints ->
            val gap = 24.dp.roundToPx()
            val trackWidth = ((constraints.maxWidth - gap * 2) / 3.2f).toInt()
            val fileWidth = constraints.maxWidth - gap * 2 - trackWidth * 2
            val fileCard = measurables[2].measure(Constraints.fixedWidth(fileWidth))
            val trackConstraints = Constraints.fixed(trackWidth, fileCard.height)
            val audioCard = measurables[0].measure(trackConstraints)
            val subtitleCard = measurables[1].measure(trackConstraints)
            layout(constraints.maxWidth, fileCard.height) {
                audioCard.placeRelative(0, 0)
                subtitleCard.placeRelative(trackWidth + gap, 0)
                fileCard.placeRelative((trackWidth + gap) * 2, 0)
            }
        }
    }
}

/** The file card; focusable only so the remote can scroll down to it. */
@Composable
private fun FileCard(v: Version, rows: List<KeyValue>, modifier: Modifier) {
    Focusable({}, modifier, shape = CardShape, focusedScale = 1f, outline = 3.dp, shadow = 0.dp, label = "文件信息") {
        Column(Modifier.fillMaxWidth().detailGlass(CardShape).padding(28.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
            Text("文件", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            v.source.fileName?.let { Text(it, fontSize = 17.sp, lineHeight = 25.sp, fontFamily = Mono, maxLines = 3, overflow = TextOverflow.Ellipsis) }
            rows.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text(row.key, fontSize = 19.sp, color = Z.textTertiary, modifier = Modifier.width(110.dp))
                    Text(row.value, fontSize = 19.sp, lineHeight = 27.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** Audio or subtitle tracks; picking a row decides what the player starts with (audio_idx / subtitle_idx). */
@Composable
private fun androidx.compose.foundation.layout.ColumnScope.TrackList(
    title: String,
    rows: List<TrackRow>,
    twoLine: Boolean,
    probed: Boolean,
    selected: Int?,
    keyPrefix: String,
    /** Emby indexes the player cannot show (shown dimmed, not selectable). */
    unusable: Set<Int> = emptySet(),
    /** Attached to the first row. */
    entry: FocusRequester? = null,
    onPick: (TrackRow) -> Unit,
) {
    Text("$title · ${rows.count { it.embyIndex != ZidooTracks.SUBTITLE_OFF }}", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
    if (rows.isEmpty()) {
        Text(if (probed) "无" else "服务器尚未探测", fontSize = 19.sp, color = Z.textTertiary, modifier = Modifier.padding(horizontal = 16.dp))
    }
    // The block's default element is the current track (ui-spec §2.14), else the first.
    val lastFocused = rememberRetained("trackFocus:$keyPrefix") { mutableStateOf<Int?>(null) }
    val entryIndex = rows.indexOfFirst { it.embyIndex == (lastFocused.value ?: selected) }.coerceAtLeast(0)
    val state = rememberRetained("trackScroll:$keyPrefix") { LazyListState(entryIndex) }
    Box(Modifier.weight(1f).fillMaxWidth().nestedScroll(detailCardScrollBoundary)) {
        @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.foundation.gestures.LocalBringIntoViewSpec provides detailCardScrollSpec) {
            LazyColumn(state = state, modifier = Modifier.fillMaxSize().padding(end = 12.dp)
                .focusProperties { onExit = {
                    if (requestedFocusDirection == FocusDirection.Up || requestedFocusDirection == FocusDirection.Down) cancelFocusChange()
                } }.focusGroup(), contentPadding = PaddingValues(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(rows, key = { "$keyPrefix:${it.embyIndex}" }, contentType = { if (twoLine) "audio" else "subtitle" }) { r ->
                    val usable = r.embyIndex !in unusable
                    // Combined subtitle attributes need their own line, rather than squeezing out the title.
                    val stacked = twoLine || r.tag?.contains(" · ") == true || !usable
                    SelectableRow(
                        { if (usable) onPick(r) },
                        modifier = Modifier.sectionEdge(up = r == rows.first(), down = r == rows.last())
                            .then(if (r == rows.getOrNull(entryIndex) && entry != null) Modifier.focusRequester(entry) else Modifier),
                        onFocus = { lastFocused.value = r.embyIndex },
                        selected = r.embyIndex == selected,
                        dimmed = !usable,
                        padding = PaddingValues(horizontal = 16.dp, vertical = if (stacked) 12.dp else 10.dp),
                        label = "$title ${r.number} ${r.language}",
                        focusKey = "$keyPrefix:${r.embyIndex}",
                    ) {
                        val tag = if (usable) r.tag else listOfNotNull(r.tag, "此格式暂不支持").joinToString(" · ")
                        val format = listOfNotNull(r.format.ifEmpty { null }, tag).joinToString(" · ")
                        if (stacked) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(r.language, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (format.isNotEmpty()) Text(format, fontSize = 17.sp, color = secondaryText(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        } else {
                            Text(r.language, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            if (format.isNotEmpty()) Text(format, fontSize = 17.sp, color = secondaryText(), maxLines = 1)
                        }
                    }
                }
            }
        }
        ListScrollIndicator(state)
    }
}

@Composable
internal fun BoxScope.ListScrollIndicator(state: LazyListState) {
    // Read scroll position during drawing, without recomposing the cards on every scroll frame.
    // 5 px track at 14 % white, thumb at 75 %, only when the list overflows (ui-spec §2.15).
    Box(Modifier.align(Alignment.CenterEnd).padding(end = 2.dp, top = 4.dp, bottom = 4.dp).width(5.dp).fillMaxHeight().drawBehind {
        val info = state.layoutInfo
        if (!state.canScrollBackward && !state.canScrollForward) return@drawBehind
        val visible = info.visibleItemsInfo
        val first = visible.firstOrNull() ?: return@drawBehind
        val total = info.totalItemsCount.toFloat().coerceAtLeast(1f)
        val viewport = (info.viewportEndOffset - info.viewportStartOffset).toFloat()
        val itemSize = (visible.sumOf { it.size } / visible.size.toFloat() + info.mainAxisItemSpacing).coerceAtLeast(1f)
        val thumb = (size.height * viewport / (total * itemSize)).coerceIn(24.dp.toPx().coerceAtMost(size.height), size.height)
        val progress = (first.index + (info.viewportStartOffset - first.offset) / itemSize) / (total - viewport / itemSize).coerceAtLeast(1f)
        drawRoundRect(Color.White.copy(alpha = 0.14f), cornerRadius = CornerRadius(size.width))
        drawRoundRect(Color.White.copy(alpha = 0.75f), topLeft = Offset(0f, (size.height - thumb) * progress.coerceIn(0f, 1f)), size = Size(size.width, thumb), cornerRadius = CornerRadius(size.width))
    })
}
