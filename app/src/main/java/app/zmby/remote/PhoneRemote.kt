package app.zmby.remote

import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.Window
import app.zmby.data.ImportSession
import app.zmby.data.ServerImportPage
import app.zmby.MainActivity
import app.zmby.PlaybackActivity
import app.zmby.ZmbyApp
import app.zmby.log.LanServer
import app.zmby.net.HttpExchange
import app.zmby.net.MiniHttpServer
import app.zmby.playback.TrackChoice
import app.zmby.ui.screens.Version
import app.zmby.data.withPlaybackProgress
import app.zmby.playback.DiscEpisode
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.Semaphore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

internal fun json(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    for ((name, value) in fields) put(name, value)
}

internal class RemoteError(val reason: String) : Exception()
internal fun reject(message: String): Nothing = throw RemoteError(message)

/** A displayed QR and a browser link are independent invitations to the same listener.
 * Only a successful exchange retires the previous controller and both invitations. */
internal class RemoteAccess(private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private inner class Invitation {
        val code = UUID.randomUUID().toString()
        val deadline = clock() + INVITE_MS
        fun matches(key: String?) = key == code && clock() < deadline
    }

    private var qr: Invitation? = null
    private var browser: Invitation? = null
    private var secret: String? = null
    private var until = clock() + INVITE_MS
    private var sequence = 0L
    @Synchronized fun expired() = clock() >= until
    @Synchronized fun revoke() {
        until = 0
        secret = null
        qr = null
        browser = null
    }

    @Synchronized fun showQr(): String {
        check(!expired())
        val invitation = Invitation()
        qr = invitation
        until = maxOf(until, invitation.deadline)
        return invitation.code
    }

    @Synchronized fun hideQr() { qr = null }

    @Synchronized fun browserLink(): String {
        check(!expired() && secret != null)
        return Invitation().also { browser = it }.code
    }

    @Synchronized fun pair(key: String?, fromBrowser: Boolean = false): String? {
        val invite = if (fromBrowser) browser else qr
        if (expired() || invite?.matches(key) != true) return null
        qr = null
        browser = null
        sequence = 0L
        until = clock() + SESSION_MS
        return UUID.randomUUID().toString().also { secret = it }
    }
    @Synchronized fun accepts(key: String?, command: Long? = null): Boolean {
        if (expired() || key == null || key != secret) return false
        if (command != null) {
            if (command <= sequence) return false
            sequence = command
        }
        until = clock() + SESSION_MS
        return true
    }

    companion object {
        const val INVITE_MS = 300_000L
        private const val SESSION_MS = 1_800_000L
    }
}

internal data class PhonePage(val page: String, val server: String? = null, val field: String? = null)

internal class PhoneRemote(private val app: ZmbyApp) {
    val transfers = MutableStateFlow<ImportSession?>(null)
    private var destination: JSONObject? = null

    /** Issued on the TV. The phone acknowledges the ID after opening the page. */
    fun show(page: PhonePage) {
        destination = json("id" to UUID.randomUUID().toString(), "page" to page.page,
            "server" to page.server, "field" to page.field)
    }

    val tv = Build.MODEL.takeUnless { it.isNullOrBlank() } ?: "电视"
    // A new instance closes the pairing dialog even when both clients have the same label.
    class Phone(val label: String)
    val phone = MutableStateFlow<Phone?>(null)
    private val windows = mutableListOf<Window>()
    private var host: MainActivity? = null
    private var goHome: (() -> Unit)? = null
    private var launching = false
    @Volatile private var session: Connection? = null

    fun attach(activity: MainActivity, home: () -> Unit) {
        host = activity
        goHome = home
    }

    fun detach(activity: MainActivity) {
        if (activity != host) return
        host = null
        goHome = null
        if (activity.isFinishing) disconnect()
    }

    fun dialog(window: Window): () -> Unit {
        windows.add(window)
        return { windows.remove(window) }
    }

    fun resumed() { launching = false }

    private fun focused() = windows.lastOrNull { it.decorView.hasWindowFocus() }
        ?: host?.window?.takeIf { it.decorView.hasWindowFocus() }

    private fun ready() = transfers.value?.pending?.value == null && !launching && app.activePlayback == null && focused() != null

    fun disconnect() {
        val old = session ?: return
        old.access.revoke()
        session = null
        phone.value = null
        destination = null
        transfers.value?.close()
        transfers.value = null
        app.appScope.launch(Dispatchers.IO) { old.http?.stop() }
    }

    fun cancelPairing() {
        session?.access?.hideQr()
        if (phone.value == null) disconnect()
    }

    suspend fun open(): String {
        session?.let { if (!it.access.expired()) return it.qrUrl() }
        disconnect()
        val connection = Connection()
        session = connection
        try {
            withContext(Dispatchers.IO) {
                val ip = LanServer.lanAddresses().firstOrNull() ?: reject("未连接局域网")
                connection.start(ip)
            }
            app.appScope.launch {
                while (session === connection && !connection.access.expired()) delay(1000)
                if (session === connection) disconnect()
            }
            return connection.qrUrl()
        } catch (e: Exception) {
            if (session === connection) disconnect()
            throw e
        }
    }

    private inner class Connection {
        val access = RemoteAccess()
        @Volatile var http: MiniHttpServer? = null
        private val library = RemoteLibrary(app)
        private val preferences = PhonePreferences(app) { checkActive() }
        private val transfer = ImportSession(app.lanServer,
            add = { e -> app.library.addServer(e.url, e.user, e.password, e.name, e.lineName) },
            backups = app.backups, relogin = { app.registry.all.map { it.config }.filter { it.needsLogin } })
        private val busy = Semaphore(1)
        private lateinit var address: String
        private var noSeek = -1L
        private var noPause = -1L

        fun qrUrl() = "http://$address/#token=${access.showQr()}"

        fun start(ip: String) {
            val listener = MiniHttpServer("remote", InetAddress.getByName(ip), listOf(0),
                accept = { MiniHttpServer.isLan(it) && (http?.connections ?: 0) < 16 },
                readTimeoutMs = 5000, handler = ::serve)
            http = listener
            address = "$ip:${listener.start()}"
            if (access.expired()) listener.stop()
        }

        private fun serve(ex: HttpExchange) {
            val req = ex.request
            val origin = req.header("origin")
            if (req.header("host") != address || (origin != null && origin != "http://$address")) return ex.sendText(403, "")
            if (req.method == "GET") {
                if (req.path == "/manage") {
                    return ex.sendText(200, ServerImportPage.html, "text/html; charset=utf-8", listOf(
                        "Content-Security-Policy" to "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; frame-ancestors 'self'; base-uri 'none'; form-action 'none'",
                        "Referrer-Policy" to "no-referrer", "X-Content-Type-Options" to "nosniff"))
                }
                val (file, type) = when (req.path) {
                    "/" -> "index.html" to "text/html"
                    "/settings.js" -> "settings.js" to "text/javascript"
                    "/remote.js" -> "remote.js" to "text/javascript"
                    "/remote.css" -> "remote.css" to "text/css"
                    else -> return ex.sendText(404, "")
                }
                val body = app.assets.open("remote/$file").bufferedReader().use { it.readText() }
                return ex.sendText(200, body, "$type; charset=utf-8", listOf(
                    "Content-Security-Policy" to "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
                    "Referrer-Policy" to "no-referrer", "X-Content-Type-Options" to "nosniff"))
            }
            if (req.method != "POST" || origin == null) return ex.sendText(403, "")
            val key = req.header("authorization")?.takeIf { it.startsWith("Bearer ") }?.drop(7)
            if (req.path == "/manage" || req.path.startsWith("/manage/")) {
                if (req.path == "/manage/ping") {
                    if (!access.accepts(key)) return ex.sendText(403, "")
                    return transfer.pairedRequest(ex)
                }
                if (!busy.tryAcquire()) return ex.sendText(409, "请稍后重试")
                try {
                    if (!access.accepts(key, req.header("x-command")?.toLongOrNull() ?: -1)) return ex.sendText(403, "")
                    if (!runBlocking(Dispatchers.Main) { ready() }) return ex.sendText(409, "请先回到电视上的 zmby")
                    return transfer.pairedRequest(ex)
                } finally { busy.release() }
            }
            if (req.path != "/api") return ex.sendText(404, "")
            val body = ex.readBody(32 * 1024) ?: return ex.sendText(400, "")
            val data = runCatching { JSONObject(body.decodeToString()) }.getOrNull()
                ?: return ex.sendText(400, "")
            val op = data.optString("op")
            val result = try {
                runBlocking {
                    withTimeout(40_000) {
                        if (op == "status") return@withTimeout if (access.accepts(key)) status(data.optString("seen")) else null
                        // Serialize handover with commands. An old tab cannot disconnect the new one.
                        if (!busy.tryAcquire()) reject("正在处理，请稍后重试")
                        try {
                            if (op == "pair") return@withTimeout withContext(Dispatchers.Main) {
                                val browser = data.optBoolean("browser")
                                if (session !== this@Connection || (!browser && !ready())) return@withContext null
                                val token = access.pair(key, browser) ?: return@withContext null
                                if (transfers.value !== transfer) {
                                    transfer.attachPaired()
                                    transfers.value = transfer
                                }
                                val agent = req.header("user-agent").orEmpty()
                                phone.value = Phone(listOf("iPhone", "iPad", "Android").firstOrNull { it in agent } ?: "浏览器")
                                // A scanner's “Open in browser” menu forwards the current URL.
                                json("token" to token, "browserToken" to if (browser) null else access.browserLink())
                            }
                            if (!access.accepts(key, data.optLong("seq", -1))) return@withTimeout null
                            when (op) {
                                "browserLink" -> json("browserToken" to access.browserLink())
                                "disconnect" -> withContext(Dispatchers.Main) { checkActive(); disconnect(); json() }
                                "settings", "saveSetting", "serverSettings", "saveServer", "saveWebDav", "libraries", "sources" -> {
                                    if (!withContext(Dispatchers.Main) { ready() }) reject("请先回到电视上的 zmby")
                                    preferences.handle(op, data)
                                }
                                "key" -> dispatchKey(data.getString("key"))
                                "control" -> control(data)
                                "play" -> library.play(data, ::launchVideo)
                                else -> library.handle(op, data)
                            }
                        } finally { busy.release() }
                    }
                }
            } catch (e: RemoteError) {
                json("error" to e.reason)
            } catch (_: Exception) {
                json("error" to "请求失败，请检查来源或重新选择")
            }
            if (result == null) ex.sendText(403, "")
            else ex.sendText(200, result.toString(), "application/json; charset=utf-8")
        }

        private fun checkActive() {
            if (access.expired()) reject("连接已关闭")
        }

        private suspend fun dispatchKey(name: String) = withContext(Dispatchers.Main) {
            checkActive()
            if (!ready()) reject("请先回到电视上的 zmby")
            val window = focused()!!
            if (name == "home") {
                if (window != host?.window) reject("请先关闭电视弹窗")
                goHome?.invoke()
            } else {
                val code = when (name) {
                    "up" -> KeyEvent.KEYCODE_DPAD_UP
                    "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                    "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                    "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                    "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
                    "back" -> KeyEvent.KEYCODE_BACK
                    "menu" -> KeyEvent.KEYCODE_MENU
                    else -> reject("无效按键")
                }
                val time = SystemClock.uptimeMillis()
                val down = KeyEvent(time, time, KeyEvent.ACTION_DOWN, code, 0)
                window.callback.dispatchKeyEvent(down)
                window.callback.dispatchKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            }
            json()
        }

        private suspend fun launchVideo(v: Version, tracks: TrackChoice, episode: Int?) {
            val ref = v.ref.withPlaybackProgress(app.recentProgress.value)
            val selected = if (ref.item.seriesDisc != null) ref else ref.copy(item = ref.item.copy(mediaSources = listOf(v.source)))
            val key = DiscEpisode.of(ref.server, selected.item, episode)
            val startMs = if (key == null) ref.item.resumeMs else
                app.discProgress.records.value[key]?.takeIf { it.sourceId == v.source.id }?.positionMs ?: 0L
            // PlaybackActivity needs this exact cut's duration and chapters before PlaybackInfo returns.
            val item = app.library.itemJson(selected)
            withContext(Dispatchers.Main) {
                checkActive()
                val activity = host ?: reject("请先回到电视上的 zmby")
                if (!ready() || focused() != activity.window) reject("请先退出播放或关闭电视弹窗")
                activity.startActivity(PlaybackActivity.intent(activity, ref.server, item, startMs, v.source.id, tracks, episode = episode))
                launching = true
            }
        }

        private suspend fun status(seen: String) = withContext(Dispatchers.Main) {
            val active = app.activePlayback
            val now = active?.let {
                val sample = it.monitor.remoteSample()
                json("id" to it.launchedAt, "title" to it.item.displayTitle, "position" to sample?.positionMs,
                    "duration" to sample?.durationMs, "playing" to sample?.playing,
                    "seek" to (sample != null && sample.durationMs > 0 && noSeek != it.launchedAt),
                    "pause" to (sample != null && noPause != it.launchedAt))
            }
            if (destination?.optString("id") == seen) destination = null
            json("tv" to tv, "ready" to ready(), "current" to now, "destination" to destination)
        }

        private suspend fun control(data: JSONObject) = withContext(Dispatchers.Main) {
            checkActive()
            val active = app.activePlayback?.takeIf { it.launchedAt == data.getLong("id") } ?: reject("播放已切换")
            val sample = active.monitor.remoteSample() ?: reject("播放器暂不可控")
            val ok = when (val action = data.getString("action")) {
                "pause", "resume" -> {
                    if (noPause == active.launchedAt) reject("播放器不支持暂停")
                    sample.playing == (action == "resume") || app.zidooStatus.setPlaying(action == "resume")
                        .also { if (!it) noPause = active.launchedAt }
                }
                "rewind", "forward" -> {
                    if (sample.durationMs <= 0 || noSeek == active.launchedAt) reject("播放器不支持跳转")
                    val target = sample.positionMs + if (action == "forward") 10000 else -10000
                    active.monitor.seekFromOverlay(target.coerceIn(0, sample.durationMs - 1))
                        .also { if (!it) noSeek = active.launchedAt }
                }
                else -> false
            }
            if (!ok) reject("播放器未接受指令")
            json()
        }
    }
}
