package app.zmby

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import app.zmby.ui.LocalNavEntry
import app.zmby.ui.NavEntry
import app.zmby.log.ZLog
import app.zmby.ui.Nav
import app.zmby.ui.filterRemoteKeys
import app.zmby.ui.RemoteInput
import app.zmby.ui.Route
import app.zmby.ui.screens.DetailScreen
import app.zmby.ui.screens.HomeScreen
import app.zmby.ui.screens.ImportScreen
import app.zmby.ui.screens.LoginScreen
import app.zmby.ui.screens.SearchScreen
import app.zmby.ui.screens.SeriesScreen
import app.zmby.ui.screens.ServersScreen
import app.zmby.ui.screens.SettingsScreen
import app.zmby.ui.theme.ZmbyTheme

class MainActivity : ComponentActivity() {
    private var jank: androidx.metrics.performance.JankStats? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.filterRemoteKeys { event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                RemoteInput.lastKeyAt = event.eventTime
                Diagnostics.keyDown(event)
                if (event.repeatCount == 0) ZLog.v("Key", KeyEvent.keyCodeToString(event.keyCode))
            }
        }
        setContent {
            ZmbyTheme {
                // Preferences are read on a background thread at startup; until then an empty frame.
                val ready by zmby.ready.collectAsState()
                if (ready) App(this)
            }
        }
        jank = Diagnostics.track(this)
        if ("winbg" in Diagnostics.drawOff) window.setBackgroundDrawable(null)
    }

    override fun onResume() {
        super.onResume()
        zmby.remote.resumed()
        jank?.isTrackingEnabled = true
    }

    override fun onPause() {
        super.onPause()
        jank?.isTrackingEnabled = false
    }

}

@Composable
private fun App(activity: MainActivity) {
    val library = androidx.compose.ui.platform.LocalContext.current.zmby.library
    val servers by androidx.compose.ui.platform.LocalContext.current.zmby.registry.lineup.collectAsState()
    val stack = remember { mutableStateListOf(NavEntry(0, if (servers.isEmpty()) Route.AddServer else Route.Home)) }
    var nextId by remember { androidx.compose.runtime.mutableLongStateOf(1L) }
    var homeTab by rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    val states = rememberSaveableStateHolder()
    val nav = remember(stack) {
        object : Nav {
            override fun go(route: Route) {
                ZLog.i("Nav", "${stack.last().route} -> $route")
                stack.add(NavEntry(nextId++, route))
            }
            override fun back() {
                if (stack.size > 1) {
                    Diagnostics.backPressed()
                    val from = stack.removeAt(stack.lastIndex)
                    states.removeState(from.id)
                    from.viewModelStore.clear()
                    if (stack.size == 1 && stack.first().route == Route.AddServer && library.servers.value.isNotEmpty()) {
                        stack.clear(); stack.add(NavEntry(nextId++,Route.Home))
                    }
                    stack.last().focus.beginRestore()
                    ZLog.i("Nav", "${from.route} -> back to ${stack.last().route} (focus ${stack.last().focus.lastKey})")
                }
            }
            override fun home(tab: Int) {
                while (stack.size > 1 && stack.last().route != Route.Home) back()
                homeTab = tab
            }
            override fun replaceAll(route: Route) {
                ZLog.i("Nav", "reset to $route")
                stack.forEach { states.removeState(it.id); it.viewModelStore.clear() }
                stack.clear()
                stack.add(NavEntry(nextId++, route))
            }
        }
    }
    androidx.compose.runtime.DisposableEffect(activity) {
        activity.zmby.remote.attach(activity) {
            if (library.servers.value.isNotEmpty()) {
                homeTab = 0
                nav.replaceAll(Route.Home)
            }
        }
        onDispose { activity.zmby.remote.detach(activity) }
    }
    app.zmby.ui.screens.PhoneApproval()
    BackHandler(enabled = stack.size > 1) { nav.back() }
    val entry = stack.last()
    androidx.compose.runtime.LaunchedEffect(entry.id) {
        Diagnostics.screen(activity, entry.route.javaClass.simpleName)
        androidx.compose.runtime.withFrameNanos { }
        Diagnostics.afterBack(entry.route.javaClass.simpleName, "first frame")
    }
    key(entry.id) {
        // Each back-stack entry owns its screen's ViewModels; they are cleared when it is popped.
        CompositionLocalProvider(LocalNavEntry provides entry, androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner provides entry) {
            states.SaveableStateProvider(entry.id) {
                when (val route = entry.route) {
                    Route.Home -> HomeScreen(nav, homeTab, onExit = activity::finish) { homeTab = it }
                    is Route.Detail -> DetailScreen(nav, route.server, route.itemId, route.resourceOnly, seed = route.seed)
                    is Route.Series -> SeriesScreen(nav, route.server, route.seriesId, route.episodeId, seed = route.seed)
                    is Route.Catalog -> app.zmby.ui.screens.CatalogRouteScreen(nav, route)
                    is Route.CatalogPerson -> app.zmby.ui.screens.CatalogPersonScreen(nav, route.source, route.id)
                    Route.Search -> SearchScreen(nav)
                    Route.Servers -> ServersScreen(nav)
                    Route.AddServer -> LoginScreen(onDone = { if(stack.size == 1) nav.replaceAll(Route.Home) else nav.back() }, onImport = { nav.go(Route.Import) })
                    Route.Import -> ImportScreen(onDone = nav::back, onBackup = { nav.go(Route.Backup) })
                    // Backup and restore run only on the phone, tablet or computer page (no file picker on the box).
                    Route.Backup -> ImportScreen(onDone = nav::back, backupTab = true)
                    Route.Settings -> SettingsScreen(nav)
                    is Route.WorkCollection -> app.zmby.ui.screens.WorkCollectionScreen(nav, route)
                    is Route.Collection -> app.zmby.ui.screens.CollectionScreen(nav, route.server, route.collectionId)
                    is Route.Person -> app.zmby.ui.screens.PersonScreen(nav, route.personKey, route.server, route.personId)
                    is Route.DataSource -> app.zmby.ui.screens.DataSourceScreen(nav, route.feature)
                    Route.Me -> app.zmby.ui.screens.MeScreen(nav)
                }
            }
        }
    }
}
