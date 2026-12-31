package app.zmby.ui

import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.View.MeasureSpec
import android.view.KeyEvent
import android.view.KeyEvent.*
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import app.zmby.aggregate.VersionMarks
import app.zmby.data.ServerConfig
import app.zmby.data.ServerLine
import app.zmby.data.ServerStatus
import app.zmby.emby.BaseItemDto
import app.zmby.emby.MediaSourceInfo
import app.zmby.search.Candidate
import app.zmby.ui.components.Focusable
import app.zmby.ui.screens.rememberBrowsePosition
import app.zmby.ui.screens.KeyMode
import app.zmby.ui.screens.SearchAside
import app.zmby.ui.screens.ServerVersionCard
import app.zmby.ui.screens.Version
import app.zmby.ui.screens.VersionGroup
import app.zmby.ui.theme.ZmbyTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class, qualifiers = "w1920dp-h1080dp-land-television-mdpi")
class RemoteScreenInputTest {
    private val controller = Robolectric.buildActivity(ComponentActivity::class.java)
    private val activity get() = controller.get()

    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + clock)
    private val recomposer = Recomposer(scope.coroutineContext)

    @Before fun setup() {
        controller.setup().windowFocusChanged(true)
        activity.window.filterRemoteKeys()
    }

    @After fun close() {
        recomposer.cancel()
        controller.pause().stop().destroy()
    }

    private fun show(content: @Composable () -> Unit): ComposeView {
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        val view = ComposeView(activity)
        view.setParentCompositionContext(recomposer)
        activity.setContentView(view)
        view.setContent { ZmbyTheme { content() } }
        frame()
        return view
    }

    // Apply input-driven state changes and lay out the updated controls before the next key.
    private fun frame() {
        Snapshot.sendApplyNotifications()
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            clock.sendFrame(SystemClock.elapsedRealtimeNanos())
        }
    }

    private fun tap(key: Int, down: Long) {
        for (action in listOf(ACTION_DOWN, ACTION_UP)) {
            val time = if (action == ACTION_DOWN) down else down + 10
            activity.window.callback.dispatchKeyEvent(KeyEvent(down, time, action, key, 0, 0, 1, 0, 0, InputDevice.SOURCE_DPAD))
        }
        frame()
    }

    @Test fun browseBackRestoresDeepViewportAndRemoteFocusUntilGenerationChanges() {
        val entry = NavEntry(1L, Route.Home)
        var browsing by mutableStateOf(true)
        var generation by mutableStateOf(1)
        lateinit var grid: LazyGridState
        lateinit var focused: MutableIntState
        val poster = FocusRequester()
        val detail = FocusRequester()
        var opened = -1
        val view = show {
            val states = rememberSaveableStateHolder()
            if (!browsing) {
                Focusable({}, Modifier.size(100.dp).focusRequester(detail)) {}
            } else states.SaveableStateProvider(entry.id) {
                CompositionLocalProvider(LocalNavEntry provides entry) {
                    val position = rememberBrowsePosition(generation)
                    grid = position.first
                    focused = position.second
                    LazyVerticalGrid(GridCells.Fixed(6), Modifier.size(600.dp, 300.dp), state = grid) {
                        items(150, key = { "$generation:$it" }) { i ->
                            val target = if (i == 74) Modifier.focusRequester(poster) else Modifier
                            Focusable({ opened = i }, target.size(100.dp), focusKey = "grid:mock:$i",
                                onFocus = { focused.intValue = i }) {}
                        }
                    }
                }
            }
        }
        scope.launch { grid.scrollToItem(66, 17) }
        frame()
        assertTrue(poster.requestFocus())
        frame()
        assertEquals(74, focused.intValue)
        browsing = false
        frame()
        assertTrue(detail.requestFocus())
        frame()
        entry.focus.beginRestore()
        browsing = true
        frame()
        // Robolectric does not always perform the layout pass after swapping the content.
        view.getChildAt(0).forceLayout()
        view.forceLayout()
        view.measure(
            MeasureSpec.makeMeasureSpec(view.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(view.height, MeasureSpec.EXACTLY),
        )
        view.layout(0, 0, view.width, view.height)
        frame()
        assertTrue(entry.focus.restored)
        assertEquals(66, grid.firstVisibleItemIndex)
        assertEquals(17, grid.firstVisibleItemScrollOffset)
        assertEquals(74, focused.intValue)
        tap(KEYCODE_DPAD_CENTER, 500)
        assertEquals(74, opened)
        generation++
        frame()
        assertEquals(0, grid.firstVisibleItemIndex)
        assertEquals(0, grid.firstVisibleItemScrollOffset)
        assertEquals(0, focused.intValue)
    }

    @Test fun versionSelectionNeedsASeparateConfirmToPlay() {
        val server = ServerStatus(ServerConfig("mock", "Mock", listOf(ServerLine("l", "Mock", "http://localhost")), "l", "", ""), 0)
        val item = BaseItemDto(id = "movie", name = "Mock", type = "Movie")
        val first = Version(server, item, MediaSourceInfo("first"))
        val other = Version(server, item, MediaSourceInfo("other"))
        val group = VersionGroup(server, listOf(first, other), "")
        var selected by mutableStateOf(first)
        val plays = mutableListOf<Version>()
        val entry = FocusRequester()
        show {
            ServerVersionCard(group, entry = { if (it == other) entry else null },
                isDefault = { it == first }, marks = { VersionMarks() }, isSelected = { it == selected },
                onFocusVersion = {}, onSelect = { selected = it }, onPlay = { version, _ -> plays.add(version) },
                knownDiscs = emptyMap(), onLine = {}, modifier = Modifier.size(560.dp))
        }
        assertTrue(entry.requestFocus())
        tap(KEYCODE_DPAD_CENTER, 200)
        assertEquals(other, selected)
        tap(KEYCODE_DPAD_CENTER, 240)
        assertTrue(plays.isEmpty())
        tap(KEYCODE_DPAD_CENTER, 400)
        assertEquals(listOf(other), plays)
    }

    @Test fun upThenConfirmOpensSearchEditorAndDoneSubmits() {
        var query by mutableStateOf("")
        var submitted: String? = null
        val keyA = FocusRequester()
        val candidates = FocusRequester()
        val view = show {
            SearchAside(query, KeyMode.Pinyin, onQueryChange = { query = it }, onKey = { query += it },
                onSpace = {}, onDelete = {}, onClear = {}, onMode = {}, onSearch = { submitted = query },
                keyA = keyA, candidates = emptyList(), candidateEntry = candidates, onPick = {})
        }
        assertTrue(keyA.requestFocus())
        tap(KEYCODE_DPAD_UP, 100)
        val host = view.getChildAt(0)
        assertFalse(host.onCheckIsTextEditor())
        tap(KEYCODE_DPAD_CENTER, 300)
        val info = android.view.inputmethod.EditorInfo()
        val connection = requireNotNull(host.onCreateInputConnection(info))
        connection.commitText("电影", 1)
        frame()
        assertEquals("电影", query)
        connection.performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE)
        frame()
        assertEquals(query, submitted)
        assertFalse(host.onCheckIsTextEditor())
        tap(KEYCODE_DPAD_DOWN, 500)
        tap(KEYCODE_DPAD_CENTER, 700)
        assertEquals(3, query.length)
    }

    @Test fun keyboardConfirmAndBackEachActOnceAndEmptyBackLeavesSearch() {
        var exits = 0
        var query by mutableStateOf("")
        val keyA = FocusRequester()
        val candidates = FocusRequester()
        show {
            BackHandler { exits++ }
            SearchAside(query, KeyMode.Pinyin, onQueryChange = { query = it }, onKey = { query += it }, onSpace = {},
                onDelete = { query = query.dropLast(1) }, onClear = {}, onMode = {}, onSearch = {},
                keyA = keyA, candidates = emptyList(), candidateEntry = candidates, onPick = {})
        }
        assertTrue(keyA.requestFocus())
        tap(KEYCODE_DPAD_CENTER, 100)
        tap(KEYCODE_DPAD_CENTER, 140)
        assertEquals("a", query)
        tap(KEYCODE_DPAD_CENTER, 300)
        assertEquals("aa", query)
        tap(KEYCODE_BACK, 500)
        tap(KEYCODE_BACK, 540)
        assertEquals("a", query)
        tap(KEYCODE_BACK, 700)
        tap(KEYCODE_BACK, 740)
        assertEquals("", query)
        assertEquals(0, exits)
        tap(KEYCODE_BACK, 900)
        assertEquals(1, exits)
    }

    @Test fun backFromCandidatesLeavesSearchWithItsQueryIntact() {
        val keyboard = FocusRequester()
        val candidate = FocusRequester()
        var exits = 0
        var deletes = 0
        show {
            BackHandler { exits++ }
            SearchAside("a", KeyMode.Pinyin, onQueryChange = {}, onKey = {}, onSpace = {}, onDelete = { deletes++ },
                onClear = {}, onMode = {}, onSearch = {}, keyA = keyboard,
                candidates = listOf(Candidate("候选影片", null)), candidateEntry = candidate, onPick = {})
        }
        assertTrue(keyboard.requestFocus())
        frame()
        assertTrue(candidate.requestFocus())
        frame()
        tap(KEYCODE_BACK, 100)
        assertEquals(0, deletes)
        assertEquals(1, exits)
    }
}
