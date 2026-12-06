package app.zmby.ui.screens

import app.zmby.Diagnostics
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.runtime.CompositionLocalProvider
import app.zmby.ui.theme.detailPageScrollSpec
import app.zmby.ui.theme.defaultScrollSpec
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import app.zmby.ui.FocusMemory
import app.zmby.ui.LocalNavEntry
import app.zmby.ui.rememberRetained
import app.zmby.ui.theme.Z
import app.zmby.ui.components.LocalSectionFocus
import app.zmby.ui.components.SectionFocus
import app.zmby.ui.components.detailGlass
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/*
 * Detail navigation (ui-spec §2.14). The page is the header and a column of blocks. 版本 and
 * 音轨与字幕 collapse to a summary bar while focus is elsewhere; 剧集, 合集, 演职人员 and 为你推荐 always
 * stay as they are. A prepared destination takes focus during key dispatch. Cold destinations
 * park on the anchor until their first layout. Page alignment can then animate independently.
 */

/** Where the alignment row rests, below the 140-high compact header. */
private val SECTION_TOP = 170.dp

/** Duration of the page alignment after a section change. */
private const val TRANSITION_MS = 200

/** The names the hold hints use for each block. */
internal val SECTION_NAMES = mapOf(
    SECTION_EPISODES to "剧集",
    SECTION_COLLECTION to "合集",
    SECTION_VERSIONS to "版本",
    SECTION_TRACKS to "音轨与字幕",
    SECTION_CAST to "演职人员",
    SECTION_RECS to "为你推荐",
)

/** What holding ↑ and ↓ jumps to from a block: its neighbours on the page (the header is not a block). */
internal data class HoldHint(val up: String?, val down: String?) {
    /** 「长按 ↑ 剧集　长按 ↓ 音轨与字幕」, without the half that has no block. */
    val text: String? get() = listOfNotNull(up?.let { "长按 ↑ $it" }, down?.let { "长按 ↓ $it" }).joinToString("　").ifEmpty { null }
}

internal fun holdHint(order: List<String>, key: String): HoldHint {
    val i = order.indexOf(key)
    if (i < 0) return HoldHint(null, null)
    return HoldHint(order.getOrNull(i - 1)?.let(SECTION_NAMES::get), order.getOrNull(i + 1)?.let(SECTION_NAMES::get))
}

/** Blocks that collapse to a summary bar; the others always keep their content. */
internal val COLLAPSIBLE = setOf(SECTION_VERSIONS, SECTION_TRACKS)

@Stable
class Accordion(first: String) {
    /** The block focus is in (or was in last): the only collapsible block shown expanded. */
    var active by mutableStateOf(first)
        internal set
    /** The block whose anchor may take focus while a transition parks focus there. */
    internal var handoff by mutableStateOf<String?>(null)
        private set
    /** The blocks on the page in order (only those that have something to show). */
    var order by mutableStateOf(emptyList<String>())
    /** Where focus goes Up from the first block (the header's play button). */
    var header: FocusRequester? = null

    /** Each block's default element: selected version, current audio, current episode, first person. */
    private val entries = HashMap<String, FocusRequester>()
    private val anchors = HashMap<String, FocusRequester>()
    /** The element focused last in each block, by focus key, to return to when it is entered again. */
    private data class LastFocus(val key: String, val requester: FocusRequester?)
    private val lastTargets = HashMap<String, LastFocus>()
    private val coordinates = HashMap<String, LayoutCoordinates>()
    private var focusedBlock: String? = null
    private var navigation: Job? = null
    private var generation = 0
    private var handoffInputAt = 0L
    // The first layout of a newly expanded panel can transfer focus before its first draw.
    private var onExpandedLayout: (() -> Unit)? = null
    private var placingSection: String? = null
    private val horizontalAfterLayout = ArrayDeque<FocusDirection>()
    private var heldJump = false

    // Bound by rememberAccordion on every composition.
    internal var scope: CoroutineScope? = null
    internal var scroll: LazyListState? = null
    internal var memory: FocusMemory? = null
    internal var focusManager: FocusManager? = null
    internal var density = 1f

    fun entry(key: String): FocusRequester = entries.getOrPut(key) { FocusRequester() }
    internal fun anchor(key: String): FocusRequester = anchors.getOrPut(key) { FocusRequester() }

    /**
     * Sets the blocks on the page; when the active block is gone, [fallback] (or the first) becomes
     * active. Reads [active] without subscribing the page to it (performance plan R4): moving between
     * blocks recomposes only the blocks that collapse or expand, not the whole page.
     */
    fun arrange(blocks: List<String>, fallback: String? = null) {
        val previous = order
        order = blocks
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            if (active !in blocks && blocks.isNotEmpty()) {
                val removed = focusedBlock == active
                val nearest = previous.indexOf(active).coerceIn(blocks.indices)
                active = if (removed) blocks[nearest] else fallback?.takeIf { it in blocks } ?: blocks.first()
                if (removed) open(active)
            }
        }
    }

    /** A single block never collapses; otherwise only the active collapsible block is expanded. */
    fun isExpanded(key: String): Boolean = key !in COLLAPSIBLE || active == key || order.size <= 1

    /** A held direction jumps once out of versions or tracks; repeats are consumed until the remote is released. */
    internal fun sectionShortcut(from: String, down: Boolean, up: Boolean, released: Boolean, heldMs: Long, jump: (Int) -> Unit): Boolean {
        if (!down && !up) return false
        if (released) {
            val consumed = heldJump
            heldJump = false
            return consumed
        }
        if (heldJump) return true
        if (from !in COLLAPSIBLE || heldMs < 450) return false
        heldJump = true
        jump(if (down) 1 else -1)
        return true
    }

    /** Records the block's current element before a key can move focus away from it. */
    internal fun noteFocus(key: String) {
        // While a transition runs, lastKey still names the source's element (focus is on an anchor).
        val memory = memory ?: return
        if (key in COLLAPSIBLE || handoff != null || memory.restorePending) return
        memory.lastKey?.let { last ->
            val requester = memory.focusedTarget?.takeIf { it.first == last }?.second
            recordFocus(key, last, requester)
        }
    }

    // A premeasured panel can receive focus before the previous panel has finished losing it.
    // Save the requester supplied by the actual child, including on the first visit with no next key.
    internal fun recordFocus(section: String, key: String, requester: FocusRequester?) {
        val previous = lastTargets[section]
        if (previous?.key != key || previous.requester !== requester) lastTargets[section] = LastFocus(key, requester)
    }

    internal fun remembered(key: String): String? = lastTargets[key]?.key

    internal fun blockFocus(key: String, focused: Boolean) {
        if (focused) {
            focusedBlock = key
            if (placingSection == null || placingSection == key) active = key
        } else if (focusedBlock == key) focusedBlock = null
    }

    /**
     * The row kept in place when [key] is entered: it lies above every block that changes height,
     * so the alignment is computed once and the resize happens beneath it. Tracks and cast keep the
     * versions bar above them; recommendations keep the cast row.
     */
    internal fun alignmentRow(key: String): String {
        val i = order.indexOf(key)
        if (i < 0) return key
        if (key == SECTION_RECS) return order.getOrNull(i - 1) ?: key
        if (key in COLLAPSIBLE || key == SECTION_CAST) return order.take(i + 1).firstOrNull { it in COLLAPSIBLE } ?: key
        return key
    }

    internal fun noteLayout(key: String, c: LayoutCoordinates) { coordinates[key] = c }

    internal fun drewOutline(key: String, view: android.view.View) {
        if (handoff != key) return
        if (!Diagnostics.enabled) return
        if (handoffInputAt != 0L && handoffInputAt == Diagnostics.pendingFeedbackAt &&
            coordinates[key]?.takeIf { it.isAttached }?.boundsInWindow()?.isEmpty == false) {
            Diagnostics.sectionCueDrawn(view, handoffInputAt)
        }
    }

    internal fun expandedLayout(key: String) {
        if (placingSection != key) return
        placingSection = null
        val finishPlacement = onExpandedLayout
        onExpandedLayout = null
        finishPlacement?.invoke()
        while (horizontalAfterLayout.isNotEmpty()) {
            val direction = horizontalAfterLayout.removeFirst()
            if (focusedBlock == key) focusManager?.moveFocus(direction)
        }
    }

    // Focus can already be on a prepared row while its siblings still have no on-screen bounds.
    // Preserve unhandled horizontal moves for the first placement of this same destination.
    internal fun deferHorizontal(key: String, direction: Key): Boolean {
        if (placingSection != key) return false
        horizontalAfterLayout.addLast(when (direction) {
            Key.DirectionLeft -> FocusDirection.Left
            Key.DirectionRight -> FocusDirection.Right
            else -> return false
        })
        return true
    }

    internal fun rememberedRequester(section: String, focusKey: String): FocusRequester? =
        lastTargets[section]?.takeIf { it.key == focusKey }?.requester

    private fun topOf(key: String): Float? = coordinates[key]?.takeIf { it.isAttached }?.positionInRoot()?.y

    internal fun cancelNavigation() {
        navigation?.cancel()
        onExpandedLayout = null
        placingSection = null
        horizontalAfterLayout.clear()
        navigation = null
        handoff = null
        heldJump = false
    }

    /** Focus came back to the header: the whole page scrolls back up so the title shows again. */
    fun showHeader() {
        cancelNavigation()
        val scroll = scroll ?: return
        if (scroll.canScrollBackward) navigation = scope?.launch { scroll.animateScrollToItem(0) }
    }

    /**
     * Moves to the block [delta] away from [from] (Up from the first goes to the header); false when
     * there is none.
     */
    fun step(from: String, delta: Int): Boolean {
        val to = order.getOrNull(order.indexOf(from) + delta)
        if (to == null) {
            val h = header ?: return false
            if (delta > 0) return false
            cancelNavigation()
            if (!runCatching { h.requestFocus() }.getOrDefault(false)) {
                navigation = scope?.launch {
                    scroll?.scrollToItem(0)
                    if (!runCatching { h.requestFocus() }.getOrDefault(false)) h.requestWhenReady()
                }
            }
            return true
        }
        if (from in COLLAPSIBLE) heldJump = true
        open(to, delta)
        return true
    }

    /**
     * Enters [to]: park on its anchor, switch blocks in one frame, align once, restore its element.
     * A block without its default element (版本 with only 「n 台未响应」) takes its first control;
     * one with no control at all is passed over in the direction of travel.
     */
    fun open(to: String, delta: Int = 1, focusKey: String? = null) {
        val scope = scope ?: return
        navigation?.cancel()
        onExpandedLayout = null
        horizontalAfterLayout.clear()
        placingSection = to.takeIf { !isExpanded(it) && it in order }
        val token = ++generation
        handoffInputAt = Diagnostics.pendingFeedbackAt
        handoff = to
        val remembered = focusKey ?: remembered(to)
        val source = memory?.lastKey
        val target = if (remembered == null) entry(to) else lastTargets[to]?.takeIf { it.key == remembered }?.requester
        val index = order.indexOf(to)
        if (index < 0) { handoff = null; return }
        val mounted = topOf(to) != null
        fun focusTarget() = target != null && runCatching { target.requestFocus() }.getOrDefault(false)
        // A mounted control acknowledges this key in dispatch; scrolling can start afterwards.
        if (mounted && focusTarget()) {
            if (placingSection == to) onExpandedLayout = {
                // A lazy row may have been replaced between premeasurement and placement.
                if (focusedBlock != to && !focusTarget()) runCatching { entry(to).requestFocus() }
            }
            active = to
            handoff = null
            navigation = scope.launch { align(to) }
            return
        }
        val placed = if (!isExpanded(to)) CompletableDeferred<Boolean>() else null
        if (placed != null) {
            onExpandedLayout = {
                placed.complete(focusTarget())
            }
            if (mounted) runCatching { anchor(to).requestFocus() }
        }
        if (mounted) active = to
        navigation = scope.launch {
            try {
                if (!mounted) scroll?.scrollToItem(index + 1, -(SECTION_TOP.value * density).toInt())
                if (placed != null) {
                    active = to
                    // A lazy item can disappear during placement as the viewport or data changes.
                    if (withTimeoutOrNull(300) { placed.await() } == true) {
                        align(to)
                        return@launch
                    }
                }
                if (isExpanded(to) && focusTarget()) {
                    active = to
                    align(to)
                    return@launch
                }
                if (!runCatching { anchor(to).requestFocus() }.getOrDefault(false) && !anchor(to).requestWhenReady(600)) return@launch
                active = to
                align(to)
                if (restore(remembered) || runCatching { entry(to).requestFocus() }.getOrDefault(false) ||
                    entry(to).requestWhenReady(300)) return@launch
                // From the anchor at the block's top, Down lands on its first control (the block's
                // focus group keeps the search inside it).
                if (focusManager?.moveFocus(FocusDirection.Down) == true) return@launch
                val next = order.getOrNull(order.indexOf(to) + delta)
                if (next != null) open(next, delta)
                // Nothing further that way: back to where focus came from.
                else if (!restore(source)) header?.requestWhenReady()
            } finally {
                if (generation == token) { onExpandedLayout = null; handoff = null }
            }
        }
    }

    /** An already-composed row card selected by the quick picker or the returning player. */
    suspend fun focusCard(section: String, card: FocusRequester) {
        cancelNavigation()
        active = section
        if (card.requestWhenReady()) kotlinx.coroutines.coroutineScope { align(section) }
    }

    private fun CoroutineScope.align(key: String) {
        val scroll = scroll ?: return
        val top = topOf(alignmentRow(key)) ?: topOf(key) ?: return
        val distance = top - SECTION_TOP.value * density
        if (kotlin.math.abs(distance) > 1) launch { scroll.animateScrollBy(distance, tween(TRANSITION_MS, easing = FastOutSlowInEasing)) }
    }

    /** Returns focus to [key] once its element is composed in the expanded block. */
    private suspend fun restore(key: String?): Boolean {
        val memory = memory ?: return false
        if (key == null) return false
        memory.lastKey = key
        memory.beginRestore()
        val request = memory.restoreRequest
        try {
            withTimeoutOrNull(300) { snapshotFlow { memory.restorePending }.first { !it } }
            return memory.restoreRequest == request && memory.restored
        } finally {
            if (memory.restoreRequest == request) memory.restorePending = false
        }
    }
}

/** Keeps the accordion of one detail page across recompositions and binds it to the page's scroll. */
@Composable
fun rememberAccordion(first: String, scroll: LazyListState): Accordion {
    val accordion = rememberRetained("detailAccordion", first) { Accordion(first) }
    accordion.scope = rememberCoroutineScope()
    accordion.scroll = scroll
    accordion.memory = LocalNavEntry.current?.focus
    accordion.focusManager = LocalFocusManager.current
    accordion.density = LocalDensity.current.density
    DisposableEffect(accordion) { onDispose { accordion.cancelNavigation() } }
    return accordion
}

/** Keep the next D-pad target near the viewport without measuring every section on entry. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun rememberDetailListState() = androidx.compose.foundation.lazy.rememberLazyListState(
    cacheWindow = androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow(ahead = 220.dp, behind = 140.dp),
)

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun DetailViewport(scroll: LazyListState, modifier: Modifier, content: LazyListScope.() -> Unit) {
    CompositionLocalProvider(LocalBringIntoViewSpec provides detailPageScrollSpec) {
        LazyColumn(modifier, state = scroll, content = content)
    }
}

/** Header is item zero; each subsequent navigable item follows Accordion.order. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
internal fun LazyListScope.detailItem(key: String, content: @Composable () -> Unit) {
    item(key = key, contentType = key) {
        CompositionLocalProvider(LocalBringIntoViewSpec provides defaultScrollSpec) { Column(Modifier.fillMaxWidth()) { content() } }
    }
}

/** A block that never collapses (剧集, 演职人员, 为你推荐). */
@Composable
fun DetailBlock(accordion: Accordion, key: String, content: @Composable () -> Unit) {
    BlockFrame(accordion, key) { content() }
}

/**
 * A collapsible block: [content] when expanded, else the `mini` bar (88 high, radius 24, 4 % white):
 * the block name (22/700, 150 wide), a one-line [summary] and the [count]. A mounted neighbour keeps its prepared controls outside the panel.
 */
@Composable
fun CollapsibleSection(
    accordion: Accordion,
    key: String,
    title: String,
    count: String?,
    barHeight: Dp = 88.dp,
    summary: @Composable RowScope.() -> Unit = {},
    content: @Composable () -> Unit,
) {
    val expanded = accordion.isExpanded(key)
    val adjacent by remember(accordion, key) {
        derivedStateOf {
            val index = accordion.order.indexOf(key)
            val activeIndex = accordion.order.indexOf(accordion.active)
            index >= 0 && activeIndex >= 0 && kotlin.math.abs(index - activeIndex) <= 1
        }
    }
    var prepared by remember { mutableStateOf(false) }
    LaunchedEffect(adjacent) {
        if (adjacent) {
            withFrameNanos { }
            snapshotFlow { accordion.scroll?.isScrollInProgress != true }.first { it }
            prepared = true
        } else prepared = false
    }
    val section = remember(accordion, key) {
        SectionFocus(
            rememberedRequester = { id -> accordion.rememberedRequester(key, id) },
            step = { delta -> accordion.step(key, delta) },
            recordFocus = { id, requester -> accordion.recordFocus(key, id, requester) },
        )
    }
    BlockFrame(accordion, key) {
        // The child receives its final constraints and focus on the first placement. Only
        // the space the section occupies in the scrolling column follows the transition.
        Layout(modifier = Modifier.animateContentSize(tween(TRANSITION_MS, easing = FastOutSlowInEasing)), content = {
            MiniBar(title, count, barHeight, summary)
            if (expanded || adjacent && prepared) {
                CompositionLocalProvider(LocalSectionFocus provides section) {
                    Box(Modifier
                        .focusProperties {
                            onEnter = {
                                if (!accordion.isExpanded(key) && accordion.handoff != key) cancelFocusChange()
                            }
                        }
                        .focusGroup()
                        .then(if (expanded) Modifier else Modifier.clearAndSetSemantics { })
                        .onGloballyPositioned { if (expanded) accordion.expandedLayout(key) }) { content() }
                }
            }
        }) { children, constraints ->
            val summaryBar = children.first().measure(constraints)
            val body = children.getOrNull(1)?.measure(constraints)
            val shown = if (expanded && body != null) body else summaryBar
            layout(shown.width, shown.height) {
                if (!expanded) summaryBar.placeRelative(0, 0)
                // Keep the adjacent lazy rows placed so a reversal reuses their RenderNodes.
                // Park outside the clipped viewport, with no visible or accessible hit target.
                body?.placeRelativeWithLayer(0, if (expanded) 0 else -body.height) {
                    alpha = if (expanded) 1f else 0f
                }
            }
        }
    }
}

/** Known vertical edges of a card's list can hand off without a spatial search of other cards. */
@Composable
internal fun Modifier.sectionEdge(up: Boolean = false, down: Boolean = false): Modifier {
    val section = LocalSectionFocus.current ?: return this
    if (!up && !down) return this
    return onKeyEvent { event ->
        event.type == KeyEventType.KeyDown && when (event.key) {
            Key.DirectionUp -> up && section.step(-1)
            Key.DirectionDown -> down && section.step(1)
            else -> false
        }
    }
}

/** Focus and key handling shared by all blocks. */
@Composable
private fun BlockFrame(accordion: Accordion, key: String, content: @Composable () -> Unit) {
    val view = LocalView.current
    var anchorFocused by remember { mutableStateOf(false) }
    val memory = LocalNavEntry.current?.focus
    val focusManager = LocalFocusManager.current
    Box(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { accordion.noteLayout(key, it) }
            .onFocusChanged { accordion.blockFocus(key, it.hasFocus) }
            .onPreviewKeyEvent { e ->
                val destination = accordion.handoff
                if (destination != null && destination != key && e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                    if (e.key == Key.DirectionUp) return@onPreviewKeyEvent accordion.step(destination, -1)
                    if (e.key == Key.DirectionDown) return@onPreviewKeyEvent accordion.step(destination, 1)
                }
                if (e.type == KeyEventType.KeyDown) accordion.noteFocus(key)
                accordion.sectionShortcut(
                    key, e.key == Key.DirectionDown, e.key == Key.DirectionUp,
                    e.type == KeyEventType.KeyUp,
                    if (e.nativeKeyEvent.isLongPress || e.nativeKeyEvent.repeatCount > 0) 450L else e.nativeKeyEvent.eventTime - e.nativeKeyEvent.downTime,
                ) { delta -> accordion.step(key, delta) }
            }
            .onKeyEvent { e ->
                if (e.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (accordion.deferHorizontal(key, e.key)) return@onKeyEvent true
                val delta = when (e.key) {
                    Key.DirectionDown -> 1
                    Key.DirectionUp -> -1
                    else -> 0
                }
                if (delta == 0) return@onKeyEvent false
                // Still parked on the anchor: the press goes on to the next block right away.
                if (accordion.handoff == key) { accordion.step(key, delta); return@onKeyEvent true }
                // Cast and recommendations each have one horizontal row; a vertical geometry
                // search would only inspect lazy children before discovering this same edge.
                if (key == SECTION_CAST || key == SECTION_RECS) {
                    accordion.step(key, delta)
                    return@onKeyEvent true
                }
                // Inside the block first; at its edge, the next block (the search cannot leave the block).
                val before = memory?.lastKey
                val moved = focusManager.moveFocus(if (delta > 0) FocusDirection.Down else FocusDirection.Up)
                // A nested onEnter can redirect focus while moveFocus itself reports cancellation.
                if (moved || memory?.lastKey != before) return@onKeyEvent true
                accordion.step(key, delta)
                true
            }
            .focusProperties {
                onExit = {
                    if (requestedFocusDirection == FocusDirection.Up || requestedFocusDirection == FocusDirection.Down) cancelFocusChange()
                }
            }
            .focusGroup(),
    ) {
        // Programmatic transfer target only: no extra stop during normal directional navigation.
        Box(Modifier.width(1.dp).height(0.dp)
            .onFocusChanged { anchorFocused = it.isFocused }
            .focusRequester(accordion.anchor(key))
            .focusProperties { canFocus = accordion.handoff == key }
            .focusable())
        Column(Modifier.fillMaxWidth()) { content() }
        Box(Modifier.matchParentSize().graphicsLayer {}
            .drawWithCache {
                val width = 3.dp.toPx()
                val inset = 80.dp.toPx()
                val top = 8.dp.toPx()
                val bounds = Size((size.width - inset * 2).coerceAtLeast(0f), (size.height - top * 2).coerceAtLeast(0f))
                val corner = CornerRadius(22.dp.toPx())
                val stroke = Stroke(width)
                onDrawBehind {
                    if (anchorFocused || accordion.handoff == key) {
                        drawRoundRect(Z.focusFill, Offset(inset, top), bounds, corner, style = stroke)
                        accordion.drewOutline(key, view)
                    }
                }
            })
    }
}

private val MiniShape = RoundedCornerShape(26.dp)

@Composable
private fun MiniBar(title: String, count: String?, height: Dp, summary: @Composable RowScope.() -> Unit) {
    Row(
        Modifier
            .padding(horizontal = 80.dp, vertical = 10.dp)
            .fillMaxWidth()
            .height(height)
            .detailGlass(MiniShape)
            .padding(horizontal = 28.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Text(title, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.width(150.dp))
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { summary() }
        if (count != null) Text(count, fontSize = 18.sp, color = Z.textTertiary, maxLines = 1)
    }
}

/** The one-line summary text of a bar (20, 75 % white, ellipsized). */
@Composable
fun RowScope.SummaryText(text: String, modifier: Modifier = Modifier) {
    Text(text, fontSize = 20.sp, color = Color.White.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier.weight(1f, fill = false))
}
