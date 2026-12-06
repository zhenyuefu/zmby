package app.zmby.ui.screens

import kotlinx.coroutines.flow.first
import androidx.compose.runtime.key
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import app.zmby.aggregate.FanOut
import app.zmby.aggregate.Keys
import app.zmby.aggregate.Outcome
import app.zmby.aggregate.Recommendation
import app.zmby.aggregate.RecommendationMerge
import app.zmby.aggregate.StoredRecommendations
import app.zmby.catalog.CatalogId
import app.zmby.data.ServerItem
import app.zmby.data.SourceFeature
import app.zmby.aggregate.Persist
import app.zmby.emby.BaseItemDto
import kotlinx.serialization.builtins.ListSerializer
import app.zmby.log.ZLog
import app.zmby.media.titleOf
import app.zmby.ui.Nav
import app.zmby.ui.Route
import app.zmby.ui.components.PosterCard2x3
import app.zmby.ui.components.RowTitle
import app.zmby.ui.components.detailTextShadow
import app.zmby.ui.components.horizontalRow
import app.zmby.ui.open
import app.zmby.zmby
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Each server's Similar answer is kept across restarts too (统一数据层 ③). */
private val SIMILAR_PERSIST = Persist(FanOut.KIND_SIMILAR, ListSerializer(BaseItemDto.serializer()))

/**
 * 为你推荐 of the work on the page (ui-spec §2.14): the stored list at once, then each server copy's
 * Similar (only servers in 资源聚合, and the page's own) and, with a TMDB token and ID, TMDB's
 * recommendations, merged by [RecommendationMerge] and stored again. Null until something is known.
 */
@Composable
internal fun rememberRecommendations(workKey: String, copies: List<ServerItem>, tmdb: CatalogId?, refresh: Int): State<List<Recommendation>?> {
    val result = remember(workKey) { mutableStateOf<List<Recommendation>?>(null) }
    LoadRecommendations(workKey, copies, tmdb, refresh, result)
    return result
}

@Composable
private fun LoadRecommendations(workKey: String, copies: List<ServerItem>, tmdb: CatalogId?, refresh: Int,
    result: MutableState<List<Recommendation>?>) {
    val app = LocalContext.current.zmby
    val token by app.settings.tmdbToken.flow.collectAsStateWithLifecycle()
    val sourceRows by app.sources.rows.collectAsStateWithLifecycle()
    val servers by app.registry.lineup.collectAsStateWithLifecycle()
    var recs by result
    LaunchedEffect(workKey) {
        app.catalog.storedRecommendations(workKey)?.let { stored -> if (recs == null) recs = stored.items }
    }
    // One copy per server, from servers that take part in 资源聚合 (the page's own server always).
    val allowed = remember(sourceRows, servers) { app.sources.servers(SourceFeature.Aggregate).toSet() }
    val asked = copies.filter { it.server != "catalog" }.distinctBy { it.server }
        .filter { it.server in allowed || it == copies.firstOrNull() }
    // A new copy joins the existing requests; a slow server only delays its own recommendations.
    val answers = asked.map { copy -> key(workKey, copy.key, refresh) {
        val answer by produceState<Outcome<List<BaseItemDto>>?>(null) {
            value = withContext(Dispatchers.IO) {
                app.fanOut.run(listOf(copy.server), FanOut.LIST_TIMEOUT_MS, share = "similar",
                    cacheMs = FanOut.RESOURCE_CACHE_MS, persist = SIMILAR_PERSIST, context = { copy.item.id }) {
                    app.library.similar(copy.server, copy.item.id)
                }.first()
            }
        }
        answer
    } }
    val fromTmdb by key(tmdb, token, refresh) {
        produceState<Result<List<app.zmby.catalog.CatalogWork>>?>(null) {
            value = if (tmdb == null || token.isBlank()) Result.success(emptyList()) else try {
                Result.success(app.catalog.recommendations(tmdb))
            } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
        }
    }
    LaunchedEffect(workKey, answers, fromTmdb, sourceRows, servers) {
        val complete = answers.none { it == null } && fromTmdb != null
        val merged = withContext(Dispatchers.Default) {
            val order = app.sources.order(SourceFeature.Aggregate)
            val lists = answers.filterIsInstance<Outcome.Ok<List<BaseItemDto>>>().sortedBy { order[it.server] ?: Int.MAX_VALUE }
                .map { it.server to it.value }
            val catalog = fromTmdb?.getOrNull().orEmpty()
            if (lists.isEmpty() && catalog.isEmpty()) return@withContext null
            val exclude = buildSet {
                add(workKey)
                copies.forEach { c ->
                    add(Keys.local(c.server, c.item))
                    RecommendationMerge.key(c.item)?.let(::add)
                }
                tmdb?.let { add("${if (it.kind == "movie") "movie" else "series"}:${it.source}:${it.id}") }
            }
            RecommendationMerge.merge(lists, catalog, exclude)
        } ?: return@LaunchedEffect
        if (merged.isNotEmpty() || complete) recs = merged
        if (complete && answers.all { it is Outcome.Ok } && fromTmdb?.isSuccess == true) {
            try {
                app.catalog.storeRecommendations(workKey, StoredRecommendations(merged, System.currentTimeMillis()))
            } catch (e: CancellationException) { throw e } catch (e: Exception) { ZLog.w("Recs", "not stored: ${e.message}") }
        }
    }
}

/** The poster of a recommendation: the first copy's, else the TMDB entry's (fetched once in full). */
@Composable
private fun posterOf(rec: Recommendation): String? {
    val app = LocalContext.current.zmby
    val ref = rec.refs.firstOrNull()
    if (ref != null) return app.library.primaryImage(ref)
    val brief = rec.catalog ?: return null
    val full by produceState(brief.poster, brief.ref.key) {
        withContext(Dispatchers.IO) {
            app.catalog.cached(brief.ref)?.poster?.let { value = it }
            if (value == null) try { value = app.catalog.work(brief.ref).poster } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }
    return full
}

/** 「2021 · 7.8」, or 「2024 · 剧集」 for a series. */
internal fun recommendationCaption(rec: Recommendation): String {
    val item = rec.copies.firstOrNull()?.item
    val year = rec.catalog?.year ?: item?.productionYear
    val series = rec.catalog?.ref?.kind == "tv" || item?.type == "Series"
    val rating = rec.catalog?.rating?.takeIf { it > 0 } ?: item?.communityRating?.takeIf { it > 0 }
    return listOfNotNull(year?.toString(), if (series) "剧集" else rating?.let { "%.1f".format(java.util.Locale.ROOT, it) }).joinToString(" · ").ifEmpty { " " }
}

internal fun recommendationTitle(rec: Recommendation): String =
    rec.catalog?.title?.takeIf { it.isNotBlank() } ?: rec.copies.firstOrNull()?.item?.let(::titleOf).orEmpty()

/**
 * 为你推荐 expanded (DetailRecs.dc.html): 240 × 360 posters in one row; 「n 个版本」 in a glass corner,
 * or an outlined 「无资源」 on a half-transparent card that opens the TMDB page.
 */
@Composable
internal fun RecommendationsBlock(nav: Nav, recs: List<Recommendation>, entry: FocusRequester) {
    val textShadow = detailTextShadow()
    val app = LocalContext.current.zmby
    val servers by app.registry.lineup.collectAsStateWithLifecycle()
    Column(Modifier.padding(vertical = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
        Box(Modifier.padding(horizontal = 80.dp)) { RowTitle("为你推荐", trailing = "${recs.size} 部", textShadow = textShadow) }
        LazyRow(Modifier.horizontalRow(), contentPadding = PaddingValues(start = 80.dp, end = 120.dp, bottom = 40.dp), horizontalArrangement = Arrangement.spacedBy(40.dp)) {
            itemsIndexed(recs, key = { _, r -> r.key }, contentType = { _, _ -> "recommendation" }) { i, rec ->
                val open = {
                    val ref = rec.refs.sortedBy { r -> servers.firstOrNull { it.id == r.server }?.order ?: Int.MAX_VALUE }.firstOrNull()
                    if (ref != null) nav.open(ref) else rec.catalog?.let { nav.go(Route.Catalog(it.ref)) }
                }
                PosterCard2x3(
                    imageUrl = posterOf(rec),
                    title = recommendationTitle(rec),
                    onClick = { open() },
                    width = 240.dp,
                    restingShadow = 18.dp,
                    captionShadow = textShadow,
                    topEnd = if (rec.hasResource) "${rec.versions} 个版本" else null,
                    subtitle = recommendationCaption(rec),
                    focusKey = "rec:${rec.key}",
                    dim = if (rec.hasResource) 1f else 0.5f,
                    modifier = if (i == 0) Modifier.focusRequester(entry) else Modifier,
                ) {
                    if (!rec.hasResource) {
                        Text(
                            "无资源",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)
                                .border(1.5.dp, Color.White.copy(alpha = 0.5f), RoundedCornerShape(percent = 50))
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }
        }
    }
}
